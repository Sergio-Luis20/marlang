<p align="center">
  <img src="docs/assets/mar-logo.png" alt="Mar Programming Language Logo" width="180" />
</p>

# Mar Programming Language

**Mar** is a statically typed, compiled systems and application programming language designed to combine low-level control (manual pointers, value structs/unions, inline assembly, and `unsafe` blocks) with modern ergonomics and memory safety (Automatic Reference Counting with `weak` references, monomorphized generics, exceptions with stack traces, structural/dynamic `dummy` objects, and safe concurrency).

This repository hosts the **Stage 0 (v0)** bootstrap compiler, written in Java and targeting **LLVM IR** (compiled to native object files via LLVM and linked with `clang`).

---

## Current Status — Stage 0 (v0)

The Stage 0 compiler has a complete core language frontend, semantic analyzer, LLVM IR backend, and a built-in zero-dependency **Language Server Protocol (LSP)** server.

- **Implemented:** Core language (Stages 1–14e-2), cross-target platform abstraction (`TargetPlatform`), and LSP v1 (`mar lsp`) + VS Code extension (`editors/vscode/`).
- **Next:** Standard library (`marstdlib`), I/O (`mario`), and threads/executors (Stage 15).
- **Long-term goal:** Self-hosting — rewriting the Mar compiler in Mar itself (Stage 17).

---

## Language Highlights

### Type System & Memory Management
- **ARC (Automatic Reference Counting):** Inline 16-byte headers, deterministic scope/temporary/exception unwinding, `weak` references with atomic promotion and cycle breaking, and thread-safe reference management.
- **Value & Reference Types:** Classes (single inheritance + interfaces), `struct` / `union` (with `pack`), `record struct` / `record class`, unified `enum` with backing types, properties (`get`/`set`/`=>`), and nested types.
- **Granular Type Qualifiers:** Pointer and view qualifiers such as `const T*`, `T* const`, `const T* const`, `const T[]`, `Slice<const T>`, `weak User[]`, and `weak User[N]`.
- **Stack Optionals (`T?`):** Zero-heap `{ i1, T }` optionals for non-nullable value types with safe navigation (`?.`), null-coalescing (`??`, `??=`), and force-unwrap (`!!`).
- **Arrays, Slices & ISP Protocols:** ARC-managed arrays (`T[]`), ARC-safe views (`Slice<T>`), fixed-size value arrays (`T[N]`), explicit heap boxing (`new (expr)` -> `T^`), and built-in `Indexable`/`WritableIndexable`/`Sliceable`/`WritableSliceable` interfaces.

### Generics, Composition & Dynamic Objects
- **Monomorphized Generics:** Bounds (`extends`/`super`/F-bounded), PECS wildcards, diamond `<>`, reified `is`/`has` checks, and multi-module deduplication (`linkonce_odr`).
- **Composition & Pattern Matching:** `is`/`as` with flow-scoping, `has`/`has set` structural checks, and `@Expose` delegation.
- **Static & Dynamic `dummy` Objects:** Heap-allocated structural/dynamic records with inheritance (`dummy Child extends Parent`), schema inspection (`matchesSchema`, `sameSchema`), cycle-safe structural `equals`/`hashCode`/`toString`, and dynamic mutation (`set`, `forceSet`, `addAll`, `toDynamic`).

### Safety, Low-Level Control & Concurrency
- **Exceptions & Stack Traces:** `Throwable`/`Error`/`Exception` hierarchy, `try`/`catch`/`finally`/`throw`, `try`-with-resources (`Closeable`), `defer` (LIFO cleanup), and zero-malloc thread-local shadow stack traces.
- **`unsafe` / `safe` & Bounds Checking:** Bounds checking enabled by default with static Bounds Check Elimination (BCE), lexical `unsafe { ... }` / `safe { ... }` blocks, `@UnsafeCall` paired dispatch slots, and runtime validation for manual `free(ptr)` outside `unsafe`.
- **Extended Inline Assembly (`asm`):** GCC/Clang/LLVM-parity inline assembly with optional dialect (`"intel"`/`"att"`), `volatile`, typed outputs, `in`/`out`/`inout`, constraints (`r`, `m`, `=m`, `i`, `=&r`, `x`), `clobber`, and `options`.
- **Concurrency & Memory Model:** `volatile` (`seq_cst`), reentrant `synchronized` blocks/methods (external monitor table with zero object header bloat), lambdas (`->`) with ARC-safe mutable captures, and deadlock-free synchronous context switching via `swap (executor)`.
- **Runtime Type Reflection:** First-class `type` values and `typeof(...)` (static and polymorphic) with `.name()`, `.superType()`, and `.isSubtypeOf(type)`.

### Modules
- **Directory-Based Modules:** No package header required; module hierarchy mirrors the directory tree with top-down `internal` visibility.
- **Multifile Logical Modules:** Contextual `import child` / `import parent` bidirectional handshakes unify multiple `.mar` files into a single logical module with shared `private` visibility.
- **Transitive Re-exports:** `public import` re-exports modules, wildcards, and aliased symbols while preserving original owner mangling and `internal` isolation.

---

## Quick Example

```mar
extern int printf(const byte* fmt, ...);

record struct Point {
    public int x;
    public int y;
}

int main() {
    Point p = { x: 10, y: 32 };
    int? maybeSum = p.x + p.y;
    string msg = "Point(\{p.x}, \{p.y}) -> sum = \{maybeSum ?? 0}\n";
    printf("%s", msg.toCReady().buffer);
    return 0;
}
```

---

## Requirements

- **JDK 25+** (or the JDK version configured in your build file)
- **LLVM** (bundled via JavaCPP LLVM bindings in the compiler dependencies)
- **Clang** available on `PATH` (used for final native linking)

---

## CLI Usage

```bash
# Build a native executable (default optimization: -O2)
mar build <file.mar> [-o <output>] [-O0|-O1|-O2|-O3] [--src <dir>] [--entry <module>] [--target <triple>]

# Compile and run immediately
mar run <file.mar> [-O0|-O1|-O2|-O3] [--src <dir>] [--entry <module>] [-- <args...>]

# Emit LLVM IR to stdout
mar ir <file.mar> [--src <dir>] [--entry <module>] [--target <triple>]

# Start the built-in Language Server (LSP)
mar lsp [--stdio | --socket <port>] [--src <dir>]
```

If you are running from the packaged JAR directly:

```bash
java -jar mar-compiler.jar build main.mar -o app
```

---

## VS Code Extension & LSP

The repository includes a lightweight VS Code extension in [`editors/vscode/`](editors/vscode/) providing TextMate syntax highlighting and a thin LSP client connected to `mar lsp` (diagnostics, hover, go-to-definition, document symbols, and context-aware completion).

### Installation

1. Copy or symlink `editors/vscode/` into your VS Code extensions directory:
   - **Windows:** `%USERPROFILE%\.vscode\extensions\mar-lang`
   - **Linux / macOS:** `~/.vscode/extensions/mar-lang`
2. Build the TypeScript LSP client inside `editors/vscode/`:
   ```bash
   cd editors/vscode
   npm install
   npm run compile
   ```
3. Configure VS Code (`settings.json`) to point to your `mar` binary or JAR:
   ```json
   {
     "mar.lsp.command": "java",
     "mar.lsp.args": ["-jar", "/path/to/mar-compiler.jar"]
   }
   ```
4. Reload VS Code. See [`editors/vscode/README.md`](editors/vscode/README.md) for socket debugging mode and all configuration options.

---

## Roadmap

- **Stage 15 (Next):** `marstdlib` (prelude, `Comparable<T>`, `Cloneable`, `Enum<T>`, `Iterable`/`Iterator`, collections), `mario` (files, streams, paths, console I/O), and concurrency (OS threads, virtual threads, executors).
- **Stage 16:** Conditional compilation / preprocessing by target architecture and OS.
- **Stage 17:** Self-hosting (Stage 1 compiler written in Mar).