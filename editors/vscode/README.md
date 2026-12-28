# Mar Language Support (VS Code)

Lightweight VS Code extension for the **Mar** programming language, providing:

- **Syntax highlighting** (`syntaxes/mar.tmLanguage.json`): keywords (including `public import` and contextual `child`/`parent`), primitive and built-in types, `@...` annotations, `r"..."`/`c"..."`/`cr"..."` strings, `"""..."""` text blocks, `\{...}` string interpolation with nested braces, Unicode escapes, integer and IEEE 754 floating-point suffixes, operators (`..`, `?.`, `??`, `??=`, `!!`, `|>`, `=>`, `->`, `===`, `!==`), and `//`, `/* */`, `/** */` comments.
- **Thin LSP client** (`src/extension.ts`): connects to the compiler's built-in `mar lsp` server (`stdio` by default, or TCP `--socket <port>` for live debugging), enabling real-time diagnostics, hover, go-to-definition, document symbols, and completion.

## Quick Start

### Syntax highlighting only (no build required)
Copy or symlink `editors/vscode` into your VS Code extensions folder and reload VS Code:
- **Linux / macOS:** `~/.vscode/extensions/mar-lang`
- **Windows:** `%USERPROFILE%\.vscode\extensions\mar-lang`

### With LSP enabled
1. Build the TypeScript client inside `editors/vscode/`:
   ```bash
   npm install
   npm run compile
   ```
2. Ensure `mar` is on your `PATH`, **or** point to the compiler JAR in VS Code `settings.json`:
   ```json
   {
     "mar.lsp.command": "java",
     "mar.lsp.args": ["-jar", "/path/to/mar-compiler.jar"]
   }
   ```
3. *(Optional)* To attach to an already running LSP server started with `mar lsp --socket 5007`:
   ```json
   {
     "mar.lsp.transport": "socket",
     "mar.lsp.socketHost": "127.0.0.1",
     "mar.lsp.socketPort": 5007
   }
   ```
4. Run **`Mar: Restart Language Server`** from the Command Palette (`Ctrl+Shift+P`) whenever you rebuild the compiler JAR.

## Extension Settings

| Setting | Default | Description |
| --- | --- | --- |
| `mar.lsp.enabled` | `true` | Enable or disable the Mar LSP client |
| `mar.lsp.transport` | `"stdio"` | Transport mode (`stdio` or `socket`) |
| `mar.lsp.command` | `"mar"` | Executable launched in `stdio` mode |
| `mar.lsp.args` | `[]` | Extra arguments passed before `lsp` |
| `mar.lsp.sourceRoot` | `""` | Optional source root passed via `--src <dir>` |
| `mar.lsp.socketHost` | `"127.0.0.1"` | TCP host used in `socket` mode |
| `mar.lsp.socketPort` | `5007` | TCP port used in `socket` mode |
| `mar.lsp.trace.server` | `"off"` | JSON-RPC trace level (`off`, `messages`, `verbose`) |
| `mar.run.useLsp` | `true` | Compile via the warm LSP server before running (falls back to CLI if unavailable) |
| `mar.run.optLevel` | `"-O0"` | Optimization level used by `Mar: Run File` (`-O0`, `-O1`, `-O2`, `-O3`) |
| `mar.build.optLevel` | `"-O2"` | Optimization level used by `Mar: Build File` (`-O0`, `-O1`, `-O2`, `-O3`) |
| `mar.run.showTimings` | `false` | Log detailed compilation timings (LSP output channel or CLI `--timings`) |

## Packaging a `.vsix` for GitHub Releases

```bash
cd editors/vscode
npm install
npm run compile
npx @vscode/vsce package
```

This produces a `.vsix` file that users can install directly via **Extensions -> `...` -> Install from VSIX...** or `code --install-extension mar-lang-*.vsix`.