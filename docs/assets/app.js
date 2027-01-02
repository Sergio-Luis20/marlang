/* Mar Documentation Interactive Helpers: Theme, Search, TOC, Copy & Mar Highlighter */
(function () {
    "use strict";

    const SEARCH_INDEX = [
        {
            "title": "Getting Started",
            "page": "Getting Started",
            "url": "index.html",
            "desc": "Mar is a compiled, statically typed systems and application language targeting LLVM, combining deterministic ARC memory management with low-level control."
        },
        {
            "title": "Quick Tour",
            "page": "Getting Started",
            "url": "index.html#quick-tour",
            "desc": "Mar is a compiled, statically typed systems and application language targeting LLVM, combining deterministic ARC memory management with low-level control."
        },
        {
            "title": "Core Design Pillars",
            "page": "Getting Started",
            "url": "index.html#design-pillars",
            "desc": "Mar is a compiled, statically typed systems and application language targeting LLVM, combining deterministic ARC memory management with low-level control."
        },
        {
            "title": "Prerequisites & Installation",
            "page": "Getting Started",
            "url": "index.html#prerequisites",
            "desc": "Mar is a compiled, statically typed systems and application language targeting LLVM, combining deterministic ARC memory management with low-level control."
        },
        {
            "title": "Building from Source",
            "page": "Getting Started",
            "url": "index.html#building-from-source",
            "desc": "Mar is a compiled, statically typed systems and application language targeting LLVM, combining deterministic ARC memory management with low-level control."
        },
        {
            "title": "Compiler CLI Reference",
            "page": "Getting Started",
            "url": "index.html#cli-reference",
            "desc": "CLI commands mar build, mar run (-O0 default), mar ir, mar lsp, --stdlib, --timings, --no-cache, --verify-ir, and --no-lld."
        },
        {
            "title": "Incremental Build Cache & Performance Flags",
            "page": "Getting Started",
            "url": "index.html#build-cache",
            "desc": "Content-addressed ~/.mar/cache (obj, ir, exe, manifest), parallel LLVM object emission, automatic LLD (-fuse-ld=lld) detection, MAR_CACHE_DIR, MAR_LINKER, and --timings."
        },
        {
            "title": "VS Code Extension",
            "page": "Getting Started",
            "url": "index.html#vscode-extension",
            "desc": "VS Code TextMate highlighting, stdio/socket LSP client, one-click warm LSP Run & Build, mar.run.optLevel (-O0..-O3), mar.build.optLevel, mar.run.showTimings, and Run File with Optimization."
        },
        {
            "title": "Naming Conventions",
            "page": "Getting Started",
            "url": "index.html#naming-conventions",
            "desc": "Mar is a compiled, statically typed systems and application language targeting LLVM, combining deterministic ARC memory management with low-level control."
        },
        {
            "title": "Types & Literals",
            "page": "Types & Literals",
            "url": "types.html",
            "desc": "Primitive types, exact IEEE 754 floats and 128-bit decimal, strings and interpolation, stack optionals T?, granular const/weak qualifiers, arrays and Slice<T>."
        },
        {
            "title": "Primitive & Built-in Types",
            "page": "Types & Literals",
            "url": "types.html#primitives",
            "desc": "Primitive types, exact IEEE 754 floats and 128-bit decimal, strings and interpolation, stack optionals T?, granular const/weak qualifiers, arrays and Slice<T>."
        },
        {
            "title": "Numeric Literals & IEEE 754 Precision",
            "page": "Types & Literals",
            "url": "types.html#numeric-literals",
            "desc": "Primitive types, exact IEEE 754 floats and 128-bit decimal, strings and interpolation, stack optionals T?, granular const/weak qualifiers, arrays and Slice<T>."
        },
        {
            "title": "Strings, Text Blocks & Interpolation",
            "page": "Types & Literals",
            "url": "types.html#strings",
            "desc": "Primitive types, exact IEEE 754 floats and 128-bit decimal, strings and interpolation, stack optionals T?, granular const/weak qualifiers, arrays and Slice<T>."
        },
        {
            "title": "Native Stack Optionals (T?)",
            "page": "Types & Literals",
            "url": "types.html#optionals",
            "desc": "Primitive types, exact IEEE 754 floats and 128-bit decimal, strings and interpolation, stack optionals T?, granular const/weak qualifiers, arrays and Slice<T>."
        },
        {
            "title": "Granular Type Qualifiers (const & weak)",
            "page": "Types & Literals",
            "url": "types.html#qualifiers",
            "desc": "Primitive types, exact IEEE 754 floats and 128-bit decimal, strings and interpolation, stack optionals T?, granular const/weak qualifiers, arrays and Slice<T>."
        },
        {
            "title": "Arrays, Views & Fixed-Size Arrays",
            "page": "Types & Literals",
            "url": "types.html#arrays-slices",
            "desc": "Primitive types, exact IEEE 754 floats and 128-bit decimal, strings and interpolation, stack optionals T?, granular const/weak qualifiers, arrays and Slice<T>."
        },
        {
            "title": "Memory & Safety",
            "page": "Memory & Safety",
            "url": "memory.html",
            "desc": "Deterministic thread-safe ARC, T^ heap boxing, raw pointers T*, weak references, defer cleanups, lexical unsafe/safe blocks, @UnsafeCall, and bounds checking."
        },
        {
            "title": "Automatic Reference Counting (ARC)",
            "page": "Memory & Safety",
            "url": "memory.html#arc",
            "desc": "Deterministic thread-safe ARC, T^ heap boxing, raw pointers T*, weak references, defer cleanups, lexical unsafe/safe blocks, @UnsafeCall, and bounds checking."
        },
        {
            "title": "Initialization Semantics & Allocators",
            "page": "Memory & Safety",
            "url": "memory.html#memory-initialization",
            "desc": "Zeroed allocation (__mar_arc_alloc / __mar_raw_calloc) for ARC types, classes, dummies, and enums vs. fast uninitialized allocation (__mar_arc_alloc_uninit / __mar_raw_alloc) for POD stack locals and POD heap arrays."
        },
        {
            "title": "Stack Values, T^, T* & weak",
            "page": "Memory & Safety",
            "url": "memory.html#managed-vs-raw",
            "desc": "Deterministic thread-safe ARC, T^ heap boxing, raw pointers T*, weak references, defer cleanups, lexical unsafe/safe blocks, @UnsafeCall, and bounds checking."
        },
        {
            "title": "Deterministic Cleanup with defer",
            "page": "Memory & Safety",
            "url": "memory.html#defer",
            "desc": "Deterministic thread-safe ARC, T^ heap boxing, raw pointers T*, weak references, defer cleanups, lexical unsafe/safe blocks, @UnsafeCall, and bounds checking."
        },
        {
            "title": "Runtime-Checked Manual free(ptr)",
            "page": "Memory & Safety",
            "url": "memory.html#safe-free",
            "desc": "Deterministic thread-safe ARC, T^ heap boxing, raw pointers T*, weak references, defer cleanups, lexical unsafe/safe blocks, @UnsafeCall, and bounds checking."
        },
        {
            "title": "Lexical unsafe / safe & @UnsafeCall",
            "page": "Memory & Safety",
            "url": "memory.html#unsafe-blocks",
            "desc": "Deterministic thread-safe ARC, T^ heap boxing, raw pointers T*, weak references, defer cleanups, lexical unsafe/safe blocks, @UnsafeCall, and bounds checking."
        },
        {
            "title": "OOP & Composition",
            "page": "OOP & Composition",
            "url": "oop.html",
            "desc": "Classes, structs, unions, records, interfaces, unified enums, properties, pattern matching (is/as), and ECS-style composition (has / has set / @Expose)."
        },
        {
            "title": "Classes, Structs, Unions, Interfaces & Records",
            "page": "OOP & Composition",
            "url": "oop.html#type-kinds",
            "desc": "Classes, structs, unions, records, interfaces, unified enums, properties, pattern matching (is/as), and ECS-style composition (has / has set / @Expose)."
        },
        {
            "title": "Constructors, Delegation & Flexible Prologues",
            "page": "OOP & Composition",
            "url": "oop.html#constructors",
            "desc": "this(...) and super(...) constructor delegation, flexible prologues (JEP 492/513), early subclass field initialization before super(...), and E3082 checks."
        },
        {
            "title": "Unified Zero-Overhead Enums",
            "page": "OOP & Composition",
            "url": "oop.html#enums",
            "desc": "Classes, structs, unions, records, interfaces, unified enums, properties, pattern matching (is/as), and ECS-style composition (has / has set / @Expose)."
        },
        {
            "title": "Properties",
            "page": "OOP & Composition",
            "url": "oop.html#properties",
            "desc": "Classes, structs, unions, records, interfaces, unified enums, properties, pattern matching (is/as), and ECS-style composition (has / has set / @Expose)."
        },
        {
            "title": "Pattern Matching (is & as)",
            "page": "OOP & Composition",
            "url": "oop.html#pattern-matching",
            "desc": "Classes, structs, unions, records, interfaces, unified enums, properties, pattern matching (is/as), and ECS-style composition (has / has set / @Expose)."
        },
        {
            "title": "Composition with has, has set & @Expose",
            "page": "OOP & Composition",
            "url": "oop.html#composition-has",
            "desc": "Classes, structs, unions, records, interfaces, unified enums, properties, pattern matching (is/as), and ECS-style composition (has / has set / @Expose)."
        },
        {
            "title": "Dummies",
            "page": "Dummies",
            "url": "dummies.html",
            "desc": "Static and dynamic heap-allocated structural objects, inheritance, destructuring parameters, schema inspection, and cycle-safe equality."
        },
        {
            "title": "Static Dummies",
            "page": "Dummies",
            "url": "dummies.html#static-dummies",
            "desc": "Static and dynamic heap-allocated structural objects, inheritance, destructuring parameters, schema inspection, and cycle-safe equality."
        },
        {
            "title": "Dynamic Dummies",
            "page": "Dummies",
            "url": "dummies.html#dynamic-dummies",
            "desc": "Static and dynamic heap-allocated structural objects, inheritance, destructuring parameters, schema inspection, and cycle-safe equality."
        },
        {
            "title": "Destructuring Parameters",
            "page": "Dummies",
            "url": "dummies.html#destructuring",
            "desc": "Static and dynamic heap-allocated structural objects, inheritance, destructuring parameters, schema inspection, and cycle-safe equality."
        },
        {
            "title": "Built-in Dummy API",
            "page": "Dummies",
            "url": "dummies.html#dummy-api",
            "desc": "Static and dynamic heap-allocated structural objects, inheritance, destructuring parameters, schema inspection, and cycle-safe equality."
        },
        {
            "title": "Generics & Protocols",
            "page": "Generics & Protocols",
            "url": "generics.html",
            "desc": "Monomorphized generics, extends/super/F-bounded and has/has set bounds, PECS wildcards, diamond inference, and built-in Indexable/Sliceable ISP protocols."
        },
        {
            "title": "Monomorphized Generic Types & Functions",
            "page": "Generics & Protocols",
            "url": "generics.html#monomorphization",
            "desc": "Monomorphized generics, extends/super/F-bounded and has/has set bounds, PECS wildcards, diamond inference, and built-in Indexable/Sliceable ISP protocols."
        },
        {
            "title": "Bounds, Structural Constraints & PECS Wildcards",
            "page": "Generics & Protocols",
            "url": "generics.html#bounds",
            "desc": "Monomorphized generics, extends/super/F-bounded and has/has set bounds, PECS wildcards, diamond inference, and built-in Indexable/Sliceable ISP protocols."
        },
        {
            "title": "Built-in ISP Protocols ([] and [a..b])",
            "page": "Generics & Protocols",
            "url": "generics.html#isp-protocols",
            "desc": "Monomorphized generics, extends/super/F-bounded and has/has set bounds, PECS wildcards, diamond inference, and built-in Indexable/Sliceable ISP protocols."
        },
        {
            "title": "Numeric & Core Generic Protocols",
            "page": "Generics & Protocols",
            "url": "generics.html#core-protocols",
            "desc": "Zero-boxing numeric bounds (Number, Integer, SignedNumber, Signed, Unsigned, FloatingPoint), Comparable, Comparator, and Cloneable."
        },
        {
            "title": "Error Handling",
            "page": "Error Handling",
            "url": "errors.html",
            "desc": "Throwable hierarchy, try/catch/multi-catch/finally, try-with-resources with Closeable, throws warnings, and zero-malloc thread-local stack traces."
        },
        {
            "title": "Built-in Exception Hierarchy",
            "page": "Error Handling",
            "url": "errors.html#hierarchy",
            "desc": "Throwable hierarchy, try/catch/multi-catch/finally, try-with-resources with Closeable, throws warnings, and zero-malloc thread-local stack traces."
        },
        {
            "title": "try, Multi-Catch, finally & throws",
            "page": "Error Handling",
            "url": "errors.html#try-catch",
            "desc": "Throwable hierarchy, try/catch/multi-catch/finally, try-with-resources with Closeable, throws warnings, and zero-malloc thread-local stack traces."
        },
        {
            "title": "Try-With-Resources (Closeable)",
            "page": "Error Handling",
            "url": "errors.html#try-with-resources",
            "desc": "Throwable hierarchy, try/catch/multi-catch/finally, try-with-resources with Closeable, throws warnings, and zero-malloc thread-local stack traces."
        },
        {
            "title": "Shadow-Stack Traces",
            "page": "Error Handling",
            "url": "errors.html#stack-traces",
            "desc": "Throwable hierarchy, try/catch/multi-catch/finally, try-with-resources with Closeable, throws warnings, and zero-malloc thread-local stack traces."
        },
        {
            "title": "Concurrency & Low-Level",
            "page": "Concurrency & Low-Level",
            "url": "concurrency.html",
            "desc": "Lambdas and closures, deadlock-free swap (exec), synchronized monitors, volatile happens-before, extended inline asm, and first-class typeof / type."
        },
        {
            "title": "Lambdas, Delegates & Functional Interfaces",
            "page": "Concurrency & Low-Level",
            "url": "concurrency.html#lambdas",
            "desc": "Lambdas and closures, deadlock-free swap (exec), synchronized monitors, volatile happens-before, extended inline asm, and first-class typeof / type."
        },
        {
            "title": "Stackless async / await & AsyncRuntime",
            "page": "Concurrency & Low-Level",
            "url": "concurrency.html#async-await",
            "desc": "Lazy stackless Promise<T>, Poll<T>, Waker, Unit, async functions/blocks/lambdas, await, AsyncRuntime, combinators, OneshotChannel, and AsyncTcpStream."
        },
        {
            "title": "OS Threads, Fibers & Reactive Streams",
            "page": "Concurrency & Low-Level",
            "url": "concurrency.html#threads-fibers",
            "desc": "Multi-platform OS threads with universal InterruptedException, M:N work-stealing FiberScheduler with native scheduling, IOPoller, TaskLocal/Ambient, and Reactive Streams Flow<T>."
        },
        {
            "title": "Synchronous Context Switch: swap (exec)",
            "page": "Concurrency & Low-Level",
            "url": "concurrency.html#swap",
            "desc": "Lambdas and closures, deadlock-free swap (exec), synchronized monitors, volatile happens-before, extended inline asm, and first-class typeof / type."
        },
        {
            "title": "synchronized & volatile Memory Model",
            "page": "Concurrency & Low-Level",
            "url": "concurrency.html#synchronized-volatile",
            "desc": "Lambdas and closures, deadlock-free swap (exec), synchronized monitors, volatile happens-before, extended inline asm, and first-class typeof / type."
        },
        {
            "title": "Extended Inline Assembly (asm)",
            "page": "Concurrency & Low-Level",
            "url": "concurrency.html#inline-asm",
            "desc": "Lambdas and closures, deadlock-free swap (exec), synchronized monitors, volatile happens-before, extended inline asm, and first-class typeof / type."
        },
        {
            "title": "First-Class type & typeof(...)",
            "page": "Concurrency & Low-Level",
            "url": "concurrency.html#typeof",
            "desc": "Lambdas and closures, deadlock-free swap (exec), synchronized monitors, volatile happens-before, extended inline asm, and first-class typeof / type."
        },
        {
            "title": "Modules & Tooling",
            "page": "Modules & Tooling",
            "url": "modules.html",
            "desc": "Directory-inferred modules, directional visibility, intra-project cyclic imports, public import re-exports, multifile import child/parent handshakes, cross-target compilation, and LSP."
        },
        {
            "title": "Directory-Based Modules & Visibility",
            "page": "Modules & Tooling",
            "url": "modules.html#module-model",
            "desc": "Directory-inferred modules, directional visibility, intra-project cyclic imports, public import re-exports, multifile import child/parent handshakes, cross-target compilation, and LSP."
        },
        {
            "title": "Import Forms & public import",
            "page": "Modules & Tooling",
            "url": "modules.html#imports",
            "desc": "Directory-inferred modules, directional visibility, intra-project cyclic imports, public import re-exports, multifile import child/parent handshakes, cross-target compilation, and LSP."
        },
        {
            "title": "Multifile Logical Modules (import child / import parent)",
            "page": "Modules & Tooling",
            "url": "modules.html#multifile",
            "desc": "Directory-inferred modules, directional visibility, intra-project cyclic imports, public import re-exports, multifile import child/parent handshakes, cross-target compilation, and LSP."
        },
        {
            "title": "Conditional Compilation & Platform Contracts",
            "page": "Modules & Tooling",
            "url": "modules.html#conditional-compilation",
            "desc": "@Platform, @file:Platform, @Expect/@Actual zero-overhead contracts, compile-time const if with dead-branch elimination, core.TargetPlatform, and strict platform isolation (E2070-E2073, E3093)."
        },
        {
            "title": "Documentation Comments (/** ... */ & /**module ... */)",
            "page": "Modules & Tooling",
            "url": "modules.html#doc-comments",
            "desc": "Structured symbol and module doc comments with @param, @return, @throws, @since, @deprecated, override inheritance, W2013 conflicts, and LSP Markdown hover."
        },
        {
            "title": "Target Platforms (--target)",
            "page": "Modules & Tooling",
            "url": "modules.html#cross-target",
            "desc": "Directory-inferred modules, directional visibility, intra-project cyclic imports, public import re-exports, multifile import child/parent handshakes, cross-target compilation, and LSP."
        },
        {
            "title": "Language Server Protocol (LSP)",
            "page": "Modules & Tooling",
            "url": "modules.html#lsp",
            "desc": "Zero-dependency JSON-RPC 2.0 LSP server (stdio/socket), diagnostics, hover, definition, completion, auto TargetPlatform switching, and warm IDE compilation (mar/compileForRun, mar/buildFile)."
        },
        {
            "title": "Roadmap",
            "page": "Modules & Tooling",
            "url": "modules.html#roadmap",
            "desc": "Directory-inferred modules, directional visibility, intra-project cyclic imports, public import re-exports, multifile import child/parent handshakes, cross-target compilation, and LSP."
        },
        {
            "title": "Projects, pack.yml & Precompiled Libraries (.marlib)",
            "page": "Modules & Tooling",
            "url": "modules.html#pack-marlib",
            "desc": "Declarative pack.yml project manifests, mar init, mar pack, mar precompile-stdlib, --stdlib-lib, .marlib ZIP archive format (manifest.yml, sources, objects, resources), and mar.stdlib.marlib in VS Code."
        },
        {
            "title": "Compile-Time Resource Embedding (embed_*)",
            "page": "Modules & Tooling",
            "url": "modules.html#embed-resources",
            "desc": "Embed static bytes, strings, directories, and virtual EmbeddedFileSystem into .rodata via embed_bytes, embed_string, embed_dir, and embed_fs."
        },
        {
            "title": "Simplified for Loops & Discard (_)",
            "page": "Types & Literals",
            "url": "types.html#foreach-and-discard",
            "desc": "Zero-copy for (T x : source), indexed for (ulong i, T x : source), contiguous rectangular arrays T[,], and unnamed discard variable _."
        },
        {
            "title": "Direct Dynamic Chaining (DynamicValue)",
            "page": "Dummies",
            "url": "dummies.html#dynamic-chaining",
            "desc": "Chained field reads, safe navigation (?.), slice/map indexing, .length, and in-place mutations on dynamic dummy values from JSON.parse/YAML.parse/XML.parse."
        },
        {
            "title": "Standard Library (marstdlib)",
            "page": "Modules & Tooling",
            "url": "modules.html#marstdlib",
            "desc": "Full marstdlib: core prelude (TargetPlatform, Promise/Poll/Waker/Unit, Mar primitive/string companions), mario I/O, strings, collections (plus Pipeline and collections.concurrent), mem & bytes, math (IEEE 754 + BigUInt/BigInt/BigDec), compression (Deflate/Zlib/Gzip/ZIP), net (TCP/UDP/TLS 1.3/proxies/AsyncTcp), security (AES-GCM/ChaCha20/Ed25519/P-256/RSA/X.509/TrustStore), concurrent (OS threads/Fibers/AsyncRuntime), reactive (Flow/SubmissionPublisher), time, random, env, os, process, validation, and testing."
        },
    ];

    // 1. Theme persistence
    const root = document.documentElement;
    const savedTheme = localStorage.getItem("mar-docs-theme");
    const prefersDark = window.matchMedia && window.matchMedia("(prefers-color-scheme: dark)").matches;
    const initialTheme = savedTheme || (prefersDark ? "dark" : "light");
    root.setAttribute("data-theme", initialTheme);

    const themeBtn = document.getElementById("theme-toggle");

    function syncThemeLabel() {
        if (!themeBtn) return;
        const dark = root.getAttribute("data-theme") === "dark";
        themeBtn.textContent = dark ? "Light" : "Dark";
        themeBtn.setAttribute("aria-label", dark ? "Switch to light theme" : "Switch to dark theme");
    }

    syncThemeLabel();

    if (themeBtn) {
        themeBtn.addEventListener("click", () => {
            const next = root.getAttribute("data-theme") === "dark" ? "light" : "dark";
            root.setAttribute("data-theme", next);
            localStorage.setItem("mar-docs-theme", next);
            syncThemeLabel();
        });
    }

    // 2. Mobile sidebar drawer
    const sidebar = document.getElementById("sidebar");
    const backdrop = document.getElementById("backdrop");
    const menuBtn = document.getElementById("menu-btn");

    function setDrawer(open) {
        if (!sidebar || !backdrop) return;
        sidebar.classList.toggle("open", open);
        backdrop.classList.toggle("open", open);
    }

    if (menuBtn) menuBtn.addEventListener("click", () => setDrawer(!sidebar.classList.contains("open")));
    if (backdrop) backdrop.addEventListener("click", () => setDrawer(false));

    // 3. Auto-build right-hand Table of Contents
    const tocList = document.getElementById("toc-list");
    if (tocList) {
        const headings = document.querySelectorAll(".content h2[id], .content h3[id]");
        headings.forEach((h) => {
            const li = document.createElement("li");
            if (h.tagName === "H3") li.className = "toc-h3";
            const a = document.createElement("a");
            a.href = "#" + h.id;
            a.textContent = h.textContent;
            li.appendChild(a);
            tocList.appendChild(li);
        });
    }

    // 4. Copy buttons on code blocks
    document.querySelectorAll(".copy-btn").forEach((btn) => {
        btn.addEventListener("click", async () => {
            const block = btn.closest(".code-block");
            const code = block ? block.querySelector("pre code") : null;
            if (!code) return;
            try {
                await navigator.clipboard.writeText(code.textContent || "");
                const prev = btn.textContent;
                btn.textContent = "Copied!";
                setTimeout(() => (btn.textContent = prev), 1400);
            } catch (_) {
                btn.textContent = "Failed";
                setTimeout(() => (btn.textContent = "Copy"), 1400);
            }
        });
    });

    // 5. Cross-page live search
    const searchInput = document.getElementById("search-input");
    const searchResults = document.getElementById("search-results");
    if (searchInput && searchResults) {
        function renderResults(query) {
            const q = query.trim().toLowerCase();
            if (!q) {
                searchResults.classList.remove("open");
                searchResults.innerHTML = "";
                return;
            }
            const terms = q.split(/\s+/).filter(Boolean);
            const matches = SEARCH_INDEX.filter((item) => {
                const hay = (item.title + " " + item.page + " " + item.desc).toLowerCase();
                return terms.every((t) => hay.includes(t));
            }).slice(0, 10);

            if (matches.length === 0) {
                searchResults.innerHTML = '<div class="search-empty">No matching topics found.</div>';
            } else {
                searchResults.innerHTML = matches
                    .map(
                        (m) =>
                            `<a class="search-item" href="${m.url}">` +
                            `<div class="search-item-title"><span>${escapeHtml(m.title)}</span>` +
                            `<span class="search-item-page">${escapeHtml(m.page)}</span></div>` +
                            `<div class="search-item-desc">${escapeHtml(m.desc)}</div></a>`
                    )
                    .join("");
            }
            searchResults.classList.add("open");
        }

        searchInput.addEventListener("input", () => renderResults(searchInput.value));
        searchInput.addEventListener("focus", () => {
            if (searchInput.value.trim()) renderResults(searchInput.value);
        });

        document.addEventListener("click", (e) => {
            if (!searchResults.contains(e.target) && e.target !== searchInput) {
                searchResults.classList.remove("open");
            }
        });

        document.addEventListener("keydown", (e) => {
            if ((e.key === "/" || ((e.ctrlKey || e.metaKey) && e.key.toLowerCase() === "k")) &&
                document.activeElement !== searchInput &&
                !/INPUT|TEXTAREA/.test((document.activeElement && document.activeElement.tagName) || "")) {
                e.preventDefault();
                searchInput.focus();
                searchInput.select();
            } else if (e.key === "Escape") {
                searchResults.classList.remove("open");
                searchInput.blur();
            }
        });
    }

    function escapeHtml(s) {
        return s
            .replace(/&/g, "&amp;")
            .replace(/</g, "&lt;")
            .replace(/>/g, "&gt;")
            .replace(/"/g, "&quot;");
    }

    // 6. Lightweight Mar syntax highlighter
    const MAR_KEYWORDS = new Set([
        "public", "private", "protected", "internal", "family", "static", "const", "weak", "volatile",
        "abstract", "sealed", "nonsealed", "default", "extern", "synchronized", "record", "when",
        "class", "struct", "union", "interface", "enum", "annotation", "dummy", "extends", "implements",
        "permits", "import", "child", "parent", "as", "is", "has", "new", "this", "super", "null", "true", "false",
        "if", "else", "while", "do", "for", "switch", "case", "break", "continue", "return", "yield",
        "throw", "throws", "try", "catch", "finally", "defer", "unsafe", "safe", "swap", "asm", "with",
        "clobber", "options", "in", "out", "inout", "sizeof", "typeof", "get", "set", "async", "await"
    ]);

  const MAR_TYPES = new Set([
    "void","boolean","byte","ubyte","short","ushort","int","uint","long","ulong","cent","ucent",
    "half","float","double","decimal","char","string","object","var","type","Slice",
    "Throwable","Error","AssertionError","StackOverflowError","OutOfMemoryError",
    "Exception","NullPointerException","CastException","IndexOutOfBoundsException",
    "IllegalArgumentException","IllegalStateException","NoSuchElementException",
    "AllocationException","UnsupportedOperationException","ArithmeticException",
    "IOException","ConcurrentModificationException","StackTraceElement",
    "Closeable","Cloneable","Comparable","Comparator","Maybe",
    "Executor","Runnable","Consumer","BiConsumer","Predicate","BiPredicate",
    "Function","BiFunction","Supplier",
    "Number","Integer","SignedNumber","Signed","Unsigned","FloatingPoint",
    "Indexable","WritableIndexable","Sliceable","WritableSliceable",
    "StringBuilder","Iterator","Iterable","Collection","List","Queue","Deque","Set","Map","MapEntry",
    "ArrayList","ArrayDeque","HashMap","HashSet","TreeMap","TreeSet",
    "InlineMode","TextSink","FrexpResult","SinCosResult",
    "Duration","Instant","Stopwatch","SystemTime","DayOfWeek","Month",
    "Date","LocalTime","DateTime","UtcOffset","OffsetDateTime",
    "Random","XoshiroRandom","SyncRandom","SecureRandom",
    "Path","FileType","FileStat","DirEntry","FileSystem","WritableFileSystem","OsFileSystem","MemoryFileSystem",
    "StdioKind","Stdio","Command","Process","ProcessOutput",
    "TargetPlatform","Unit","Poll","Waker","TaskContext","Promise",
    "InterruptedException","CancellationException","BrokenBarrierException","BufferOverflowException",
    "AsyncRuntime","TaskHandle","OneshotChannel","OneshotSender","OneshotReceiver","SelectResult",
    "AtomicBool","AtomicInt","AtomicLong","AtomicULong","Mutex","RwLock","ReentrantLock",
    "Semaphore","CountDownLatch","CyclicBarrier","Once","WaitEvent","CancelToken","Channel",
    "ThreadPool","ThreadScope","JoinHandle","TaskLocal","Ambient","IOPoller","IOWaker","IOSource",
    "IOEvent","IOInterest","FiberScheduler","FiberHandle","FiberScope","ScheduledFuture",
    "Pipeline","IndexedItem","ConcurrentHashMap","ConcurrentHashSet","ConcurrentQueue",
    "ConcurrentDeque","BlockingQueue","CopyOnWriteArrayList",
    "ByteOrder","ByteBuffer","BigUInt","BigInt","BigDec","MutBigUInt","MutBigInt","MutBigDec","RoundingMode",
    "Crc32","Adler32","ZipArchive","ZipEntry","ZipFileSystem",
    "Ipv4Addr","Ipv6Addr","IpAddr","SocketAddr","TcpStream","TcpListener","UdpSocket",
    "AsyncTcpStream","AsyncTcpListener","TlsStream","TlsConfig","ProxyConfig",
    "Sha256","Sha512","Blake2b","Hmac","AesGcm","ChaCha20Poly1305","X509Certificate","TrustStore",
    "Publisher","Subscriber","Subscription","Processor","Flow","SubmissionPublisher","BackpressureStrategy",
    "Enum","EnumSet","EnumMap","BiMap","HashBiMap","ReadOnlyIterable","ReadOnlyIterator",
    "Hashable","HashBuilder","SipHasher","FxHasher","TreeCodec","TextSource","EmbeddedEntry","EmbeddedFileSystem",
    "DataInputStream","DataOutputStream","PipedInputStream","PipedOutputStream","LimitedInputStream",
    "CountingInputStream","CountingOutputStream","NullInputStream","NullOutputStream","TeeOutputStream",
    "SequenceInputStream","PushbackInputStream","HashingInputStream","HashingOutputStream",
    "HttpClient","HttpClientConfig","HttpServer","HttpServerConfig","HttpRequest","HttpResponse",
    "HttpHeaders","HttpMethod","MultipartForm","MultipartPart","WebSocket","Http2Client","Http3Client","FtpClient",
    "Regex","Match","JsonValue","JsonCodec","JSON","YamlValue","YamlCodec","YAML","XmlNode","XmlCodec","XML",
    "Image","ImageInfo","Color","PixelFormat","ImageCodec","PngCodec","PNG",
    "AudioBuffer","AudioFormat","AudioInfo","AudioCodec","WavCodec","WAV",
    "Uuid","ArgumentParser","Logger","Connection","PreparedStatement","ResultSet",
    "CpuFeatures","SimdMask","U8x16","I32x4","F32x4","F64x2","U8x32","F32x8","F64x4"
  ]);

    const MAR_TOKEN_RE = new RegExp(
        [
            '(\\/\\*[\\s\\S]*?\\*\\/|\\/\\/[^\\n]*)',
            '((?:cr|c|r)?"""[\\s\\S]*?"""|(?:cr|c|r)?"(?:\\\\.|[^"\\\\\\n])*")',
            "('(?:\\\\.|[^'\\\\\\n])*')",
            '(@(?:file:)?[A-Za-z_][A-Za-z0-9_]*)',
            '(\\b0[xX][0-9a-fA-F_]+(?:\\.[0-9a-fA-F_]+)?(?:[pP][+-]?[0-9_]+)?[a-zA-Z0-9]*\\b|' +
            '\\b0[bB][01_]+[a-zA-Z0-9]*\\b|' +
            '\\b[0-9][0-9_]*(?:\\.[0-9_]+)?(?:[eE][+-]?[0-9_]+)?[a-zA-Z0-9]*\\b)',
            '(\\b[A-Za-z_][A-Za-z0-9_]*\\b)'
        ].join("|"),
        "g"
    );

    function highlightStringWithInterp(raw) {
        if (/^(?:cr|c|r)/.test(raw)) {
            return `<span class="tok-str">${escapeHtml(raw)}</span>`;
        }
        let out = "";
        let i = 0;
        while (i < raw.length) {
            const idx = raw.indexOf("\\{", i);
            if (idx === -1) {
                out += `<span class="tok-str">${escapeHtml(raw.slice(i))}</span>`;
                break;
            }
            if (idx > i) {
                out += `<span class="tok-str">${escapeHtml(raw.slice(i, idx))}</span>`;
            }
            let depth = 1;
            let j = idx + 2;
            while (j < raw.length && depth > 0) {
                if (raw[j] === "{") depth++;
                else if (raw[j] === "}") depth--;
                j++;
            }
            const expr = raw.slice(idx + 2, depth === 0 ? j - 1 : j);
            out += `<span class="tok-interp">\\{</span>${highlightMar(expr)}<span class="tok-interp">}</span>`;
            i = j;
        }
        return out;
    }

    function highlightMar(src) {
        let out = "";
        let last = 0;
        MAR_TOKEN_RE.lastIndex = 0;
        let m;
        while ((m = MAR_TOKEN_RE.exec(src)) !== null) {
            if (m.index > last) {
                out += escapeHtml(src.slice(last, m.index));
            }
            const [full, com, str, chr, ann, num, id] = m;
            if (com) {
                out += `<span class="tok-com">${escapeHtml(com)}</span>`;
            } else if (str) {
                out += highlightStringWithInterp(str);
            } else if (chr) {
                out += `<span class="tok-str">${escapeHtml(chr)}</span>`;
            } else if (ann) {
                out += `<span class="tok-ann">${escapeHtml(ann)}</span>`;
            } else if (num) {
                out += `<span class="tok-num">${escapeHtml(num)}</span>`;
            } else if (id) {
                if (MAR_KEYWORDS.has(id)) {
                    out += `<span class="tok-kw">${escapeHtml(id)}</span>`;
                } else if (MAR_TYPES.has(id) || /^[A-Z][A-Za-z0-9_]*$/.test(id)) {
                    out += `<span class="tok-ty">${escapeHtml(id)}</span>`;
                } else if (src[MAR_TOKEN_RE.lastIndex] === "(") {
                    out += `<span class="tok-fn">${escapeHtml(id)}</span>`;
                } else {
                    out += escapeHtml(id);
                }
            } else {
                out += escapeHtml(full);
            }
            last = MAR_TOKEN_RE.lastIndex;
        }
        if (last < src.length) {
            out += escapeHtml(src.slice(last));
        }
        return out;
    }

    document.querySelectorAll("pre code.lang-mar").forEach((el) => {
        el.innerHTML = highlightMar(el.textContent || "");
    });
})();
