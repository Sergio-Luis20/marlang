<p align="center">
  <img src="docs/assets/mar-logo.png" alt="Mar Programming Language Logo" width="180" />
</p>

# Mar Programming Language

**Mar** is a statically typed, compiled systems and application programming language designed to combine low-level control (manual pointers, value structs/unions, inline assembly, and `unsafe` blocks) with modern ergonomics and memory safety (Automatic Reference Counting with `weak` references, monomorphized generics, exceptions with stack traces, structural/dynamic `dummy` objects, conditional compilation, and full OS-thread / fiber / stackless `async`/`await` concurrency).

This repository hosts the **Stage 0 (v0)** bootstrap compiler, written in Java and targeting **LLVM IR** (compiled to native object files via LLVM and linked with `clang` / `lld`).

---

## Current Status — Stage 0 (`v0.1.6-alpha`)

The Stage 0 compiler has a complete core language frontend, semantic analyzer, multi-phase module graph compiler (including intra-project cyclic imports), LLVM IR backend with incremental caching, a zero-dependency **Language Server Protocol (LSP)** server with warm IDE compilation, and a comprehensive standard library (`marstdlib`).

- **Implemented:**
  - **Core Language (Stages 1–14e):** ARC + `weak`, value/reference types, records, unified enums, properties, monomorphized generics, `dummy` objects, exceptions & shadow stack traces, `defer`, lexical `unsafe`/`safe` + `@UnsafeCall`, extended `asm`, `swap (executor)`, `synchronized`/`volatile`, and `typeof(...)`.
  - **Standard Library (`marstdlib` — Stage 15):** `core` (including Mar-backed primitive & `string` companions, `TargetPlatform`, `Promise<T>`/`Poll<T>`/`Waker`/`Unit`, `Maybe<T>`, numeric & indexing/slicing protocols), `mario` (cross-platform I/O, `Path`, virtual `FileSystem`), `strings`, `validation`, `testing`, `collections` (plus `collections.pipeline` lazy pipelines and `collections.concurrent`), `mem`, `bytes`, `math` (all 4 IEEE 754 precisions + arbitrary-precision `BigUInt`/`BigInt`/`BigDec`), `time`, `random`, `env`, `os`, `process`, `compression` (CRC-32/Adler-32/Deflate/Zlib/Gzip/ZIP/`ZipFileSystem`), `net` (TCP/UDP/DNS, pure-Mar TLS 1.3, SOCKS5 & HTTP `CONNECT` proxies, `AsyncTcpListener`/`AsyncTcpStream`), `security` (hashes, HMAC, HKDF/PBKDF2, AES-GCM, ChaCha20-Poly1305, X25519, Ed25519, P-256, RSA, ASN.1/DER, PEM, X.509 v3, OS `TrustStore`), `concurrent` (atomics, OS threads with universal interruption, sync primitives, channels, `IOPoller`, M:N work-stealing `FiberScheduler`, stackless `AsyncRuntime`), and `reactive` (Reactive Streams & `Flow<T>`).
  - **Conditional Compilation (Stage 16 — Phases 1 & 2):** `@Platform`, `@file:Platform`, `@Expect`/`@Actual` contracts with strict isolation (`E2073`), plus compile-time `const if` with dead-branch elimination and `core.TargetPlatform`.
  - **Intra-Project Cyclic Imports:** Multi-phase cross-module resolution supporting direct, transitive, single-symbol, wildcard, and cyclic `public import` re-exports, with cross-module `E2040`/`E2033` validation, cycle-safe `BuildCache`, and full LSP support.
  - **Tooling:** Incremental 4-layer disk build cache (`obj/`, `ir/`, `exe/`, `manifest/`), parallel object emission, automatic `lld` detection, `mar lsp` (`stdio`/`socket`) with warm compilation (`mar/compileForRun`, `mar/buildFile`), and VS Code extension (`editors/vscode/`).
- **Long-term goal:** Self-hosting — rewriting the Mar compiler and runtime in Mar itself (Stage 17).

---

## Language Highlights

### Type System & Memory Management
- **ARC (Automatic Reference Counting):** Inline 16-byte headers, deterministic scope/temporary/exception unwinding, `weak` references with atomic promotion and cycle breaking, thread-safe reference management, and separate zeroed vs. fast uninitialized POD allocators.
- **Value & Reference Types:** Classes (single inheritance + interfaces), `struct` / `union` (with `pack`), `record struct` / `record class`, unified zero-overhead `enum` with backing types, properties (`get`/`set`/`=>`), and nested types.
- **Exact IEEE 754 & 128-bit Numerics:** `byte`..`cent`, `ubyte`..`ucent`, `half` (f16), `float` (f32), `double` (f64), and `decimal` (fp128) with exact round-to-nearest-even literals and pure-LLVM-IR helpers (zero `libm`/`compiler-rt` dependency).
- **Granular Type Qualifiers:** Pointer and view qualifiers such as `const T*`, `T* const`, `const T* const`, `const T[]`, `Slice<const T>`, `weak User[]`, and `weak User[N]`.
- **Stack Optionals (`T?`):** Zero-heap `{ i1, T }` optionals for non-nullable value types with safe navigation (`?.`), null-coalescing (`??`, `??=`), and postfix force-unwrap (`!`).
- **Arrays, Slices & ISP Protocols:** ARC-managed arrays (`T[]`), ARC-safe views (`Slice<T>`), fixed-size value arrays (`T[N]`), explicit heap boxing (`new (expr)` -> `T^`), and built-in `Indexable`/`WritableIndexable`/`Sliceable`/`WritableSliceable` interfaces.

### Generics, Composition & Dynamic Objects
- **Monomorphized Generics:** Zero-boxing specialization, upper/lower/F-bounded bounds, numeric protocols (`Number`, `Integer`, `SignedNumber`, `Signed`, `Unsigned`, `FloatingPoint`), `has` constraints, PECS wildcards, diamond `<>`, reified `is`/`has` checks, and multi-module deduplication (`linkonce_odr`).
- **Composition & Pattern Matching:** `is`/`as` with flow-scoping, `has`/`has set` structural checks, and `@Expose` delegation.
- **Static & Dynamic `dummy` Objects:** Heap-allocated structural/dynamic records with inheritance (`dummy Child extends Parent`), destructuring parameters, schema inspection (`matchesSchema`, `sameSchema`), cycle-safe structural `equals`/`hashCode`/`toString`, and dynamic mutation (`set`, `forceSet`, `addAll`, `toDynamic`).

### Safety, Concurrency & Low-Level Control
- **Exceptions & Stack Traces:** `Throwable`/`Error`/`Exception` hierarchy (including `InterruptedException`), `try`/`catch`/multi-catch/`finally`/`throw`, `try`-with-resources (`Closeable`), `defer` (LIFO cleanup), and zero-malloc thread-local shadow stack traces.
- **Full Concurrency Stack:**
  - **OS Threads & Synchronization:** Multi-platform OS threads with universal `InterruptedException` across sleeps, joins, sync primitives (`Mutex`, `RwLock`, `ReentrantLock`, `Semaphore`, `CountDownLatch`, `CyclicBarrier`, `WaitEvent`, `Channel`), and blocking I/O (`IOPoller`).
  - **Green Threads / Fibers:** M:N work-stealing `FiberScheduler` with integrated `IOPoller`, timer min-heap, native task scheduling, and unified `TaskLocal<T>`/`Ambient<T>` context propagation.
  - **Stackless `async` / `await`:** Lazy `core.Promise<T>` / `Poll<T>` / `Waker` / `Unit` state machines compiled directly to LLVM IR, `async` functions/methods/blocks/lambdas, `AsyncRuntime`, combinators (`async_join_all`, `async_select`, `async_timeout`, `async_oneshot`), and `AsyncTcpListener`/`AsyncTcpStream`.
  - **Pipelines & Reactive Streams:** Lazy `collections.pipeline` (`Pipeline<T>`) and backpressure-aware `reactive` (`Publisher<T>`, `Subscriber<T>`, `Flow<T>`) integrated directly with the `|>` pipeline operator.
  - **Low-Level Primitives:** `volatile` (`seq_cst`), reentrant `synchronized` blocks/methods (external monitor table with zero object header bloat), lambdas (`->`) with ARC-safe mutable captures, deadlock-free `swap (executor)`, and LLVM-parity extended inline `asm`.
- **`unsafe` / `safe` & Bounds Checking:** Bounds checking enabled by default with static Bounds Check Elimination (BCE), lexical `unsafe { ... }` / `safe { ... }` blocks, `@UnsafeCall` paired dispatch slots, and runtime validation for manual `free(ptr)` outside `unsafe`.
- **Runtime Type Reflection:** First-class `type` values and `typeof(...)` (static and polymorphic) with `.name()`, `.superType()`, and `.isSubtypeOf(type)`.

### Modules & Conditional Compilation
- **Directory-Based Modules & Cyclic Imports:** Module hierarchy mirrors the directory tree with top-down `internal` visibility, `public import` transitive re-exports, and multi-phase intra-project cyclic import support.
- **Multifile Logical Modules:** Contextual `import child` / `import parent` bidirectional handshakes unify multiple `.mar` files into a single logical module with shared `private` visibility.
- **Conditional Compilation:** `@Platform(...)`, `@file:Platform(...)`, `@Expect`/`@Actual` contracts, and compile-time `const if` driven by `core.TargetPlatform` (zero runtime overhead, dead branch discarded statically).

---

## Quick Example

```mar
import mario;

public record struct Point {
    public int x;
    public int y;
}

int main() {
    Point p = Point(10, 32);
    int? maybeSum = p.x + p.y;
    const if (TargetPlatform.IS_WINDOWS) {
        stdout.println("Point(\{p.x}, \{p.y}) on Windows -> sum = \{maybeSum ?? 0}");
    } else {
        stdout.println("Point(\{p.x}, \{p.y}) on \{TargetPlatform.OS} -> sum = \{maybeSum ?? 0}");
    }
    return 0;
}
```

---

## Requirements

- **JDK 25+** (required to run the Stage 0 compiler JAR or build from source)
- **LLVM** (bundled via JavaCPP LLVM bindings in the compiler dependencies)
- **Clang** available on `PATH` (used for final native linking; `lld` is auto-detected when available)

---

## CLI Usage

```bash
# Build a native executable (default optimization: -O2, uses incremental disk cache)
mar build <file.mar> [-o <output>] [-O0|-O1|-O2|-O3] [--src <dir>] [--stdlib <dir>] [--target <triple>] [--no-cache] [--verify-ir] [--no-lld] [--timings]

# Compile and run immediately (fast dev default: -O0 + cached .obj/.exe/manifest)
mar run <file.mar> [-O0|-O1|-O2|-O3] [--src <dir>] [--stdlib <dir>] [--no-cache] [--verify-ir] [--no-lld] [--timings] [-- <args...>]

# Emit LLVM IR to stdout
mar ir <file.mar> [--src <dir>] [--stdlib <dir>] [--target <triple>]

# Start the built-in Language Server (LSP) with warm IDE compilation
mar lsp [--stdio | --socket <port>] [--src <dir>] [--stdlib <dir>]
```

If you are running from the packaged JAR directly:

```bash
java -jar mar-compiler.jar build main.mar -o app
```

---

## VS Code Extension & LSP

The repository includes a lightweight VS Code extension in [`editors/vscode/`](editors/vscode/) providing TextMate syntax highlighting, multiline doc-comment continuation, one-click warm LSP **Run** / **Build**, and a thin LSP client connected to `mar lsp` (diagnostics, Markdown hover with doc comments, go-to-definition including `marstdlib/core/*.mar`, document symbols, automatic `TargetPlatform` switching, and context-aware completion).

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

## Documentation

Full language reference, formal grammar (`docs/mar.ebnf`), and standard library overview are available under [`docs/`](docs/index.html).

---

## Roadmap

- **Stage 15 (Completed):** Full `marstdlib` (`core`, `mario`, `strings`, `validation`, `testing`, `collections`, `collections.concurrent`, `collections.pipeline`, `mem`, `bytes`, `math` + arbitrary-precision arithmetic, `time`, `random`, `env`, `os`, `process`, `compression`, `net` + TLS 1.3 / proxies / async TCP, `security` + X.509 / OS trust store, `concurrent` OS threads / Fibers / `AsyncRuntime`, and `reactive`).
- **Stage 16 (Completed):** Conditional compilation Phase 1 (`@Platform`, `@file:Platform`, `@Expect`/`@Actual`) & Phase 2 (`const if` + `core.TargetPlatform` + Mar-backed core companions), plus intra-project cyclic imports.
- **Stage 17 (Next — Self-Hosting):** Low-level self-hosting primitives (`@Naked`, `@Intrinsic`, `threadlocal`), runtime migration to pure Mar, and rewriting the Mar compiler in Mar itself.
