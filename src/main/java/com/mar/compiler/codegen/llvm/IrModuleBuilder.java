package com.mar.compiler.codegen.llvm;

import java.util.*;

public final class IrModuleBuilder {

    public record StringGlobal(String globalName, int arrayLength, int utf8ByteLength) {
    }

    public record BytesGlobal(String globalName, int byteLength) {
    }

    private final List<String> headerComments = new ArrayList<>();
    private final Map<String, StringGlobal> stringLiterals = new LinkedHashMap<>();
    private final Map<String, BytesGlobal> rawBytesGlobals = new LinkedHashMap<>();
    private final Map<String, StringGlobal> rawNullTermBytesGlobals = new LinkedHashMap<>();
    private int embeddedDirCounter = 0;
    private final List<String> globalDefinitions = new ArrayList<>();
    private final Set<String> definedGlobals = new HashSet<>();
    private final Map<String, String> externDeclarations = new LinkedHashMap<>();
    private final List<String> functionDefinitions = new ArrayList<>();
    private final Set<String> definedFunctions = new HashSet<>();
    private final List<String> typeDefinitions = new ArrayList<>();
    private final Set<String> definedTypes = new HashSet<>();

    public void addComment(String comment) {
        headerComments.add("; " + comment);
    }

    public StringGlobal internString(String value) {
        return stringLiterals.computeIfAbsent(value, text -> {
            int id = stringLiterals.size();
            String name = "@.str." + id;
            LlvmTypeMapper.EncodedBytes encoded = LlvmTypeMapper.encodeUtf8NullTerminated(text);
            globalDefinitions.add(
                    name + " = private unnamed_addr constant ["
                            + encoded.arrayLength() + " x i8] " + encoded.llvmLiteral() + ", align 1"
            );
            return new StringGlobal(name, encoded.arrayLength(), encoded.utf8ByteLength());
        });
    }

    public BytesGlobal internRawBytes(byte[] bytes) {
        if (bytes == null || bytes.length == 0) {
            return new BytesGlobal("null", 0);
        }
        String key = com.mar.compiler.driver.BuildCache.sha256Bytes(bytes);
        return rawBytesGlobals.computeIfAbsent(key, _ -> {
            int id = rawBytesGlobals.size();
            String name = "@.emb." + id;
            LlvmTypeMapper.EncodedBytes encoded = LlvmTypeMapper.encodeRawBytes(bytes);
            globalDefinitions.add(
                    name + " = private unnamed_addr constant ["
                            + encoded.arrayLength() + " x i8] " + encoded.llvmLiteral() + ", align 1"
            );
            return new BytesGlobal(name, bytes.length);
        });
    }

    public StringGlobal internBytesNullTerminated(byte[] bytes) {
        byte[] safe = bytes != null ? bytes : new byte[0];
        String key = com.mar.compiler.driver.BuildCache.sha256Bytes(safe);
        return rawNullTermBytesGlobals.computeIfAbsent(key, _ -> {
            int id = rawNullTermBytesGlobals.size();
            String name = "@.embstr." + id;
            LlvmTypeMapper.EncodedBytes encoded = LlvmTypeMapper.encodeBytesNullTerminated(safe);
            globalDefinitions.add(
                    name + " = private unnamed_addr constant ["
                            + encoded.arrayLength() + " x i8] " + encoded.llvmLiteral() + ", align 1"
            );
            return new StringGlobal(name, encoded.arrayLength(), encoded.utf8ByteLength());
        });
    }

    public String internEmbeddedEntryArray(String entryLlvmType, List<String> entryConstants) {
        if (entryConstants == null || entryConstants.isEmpty()) {
            return "null";
        }
        int id = embeddedDirCounter++;
        String name = "@.embdir." + id;
        StringBuilder sb = new StringBuilder();
        sb.append(name).append(" = private unnamed_addr constant [")
                .append(entryConstants.size()).append(" x ").append(entryLlvmType).append("] [");
        for (int i = 0; i < entryConstants.size(); i++) {
            if (i > 0) sb.append(", ");
            sb.append(entryLlvmType).append(' ').append(entryConstants.get(i));
        }
        sb.append("], align 8");
        globalDefinitions.add(sb.toString());
        return name;
    }

    public void addGlobalDefinition(String irLine) {
        if (irLine.startsWith("@")) {
            int eq = irLine.indexOf('=');
            if (eq > 1) {
                String sym = irLine.substring(0, eq).trim();
                if (!definedGlobals.add(sym)) {
                    return;
                }
                externDeclarations.remove(sym);
                externDeclarations.remove(sym.substring(1));
            }
        }
        globalDefinitions.add(irLine);
    }

    public void declareExtern(String symbolName, String fullDeclaration) {
        String bare = symbolName.startsWith("@") ? symbolName.substring(1) : symbolName;
        if (definedFunctions.contains(bare) || definedGlobals.contains("@" + bare) || definedGlobals.contains(symbolName)) {
            return;
        }
        externDeclarations.putIfAbsent(symbolName, fullDeclaration);
    }

    public void addFunction(FunctionBuilder fn) {
        String definedName = fn.extractDefinedSymbolName();
        if (definedName != null) {
            if (!definedFunctions.add(definedName)) {
                return;
            }
            externDeclarations.remove(definedName);
            externDeclarations.remove("@" + definedName);
        }
        functionDefinitions.add(fn.build());
    }

    public void addTypeDefinition(String irLine) {
        String key = irLine;
        int eq = irLine.indexOf('=');
        if (eq > 0) {
            key = irLine.substring(0, eq).trim();
        }
        if (definedTypes.add(key)) {
            typeDefinitions.add(irLine);
        }
    }

    public String build() {
        StringBuilder sb = new StringBuilder();
        for (String comment : headerComments) {
            sb.append(comment).append('\n');
        }
        if (!headerComments.isEmpty()) {
            sb.append('\n');
        }

        if (!typeDefinitions.isEmpty()) {
            for (String td : typeDefinitions) {
                sb.append(td).append('\n');
            }
            sb.append('\n');
        }

        if (!globalDefinitions.isEmpty()) {
            for (String g : globalDefinitions) {
                sb.append(g).append('\n');
            }
            sb.append('\n');
        }

        if (!externDeclarations.isEmpty()) {
            for (String decl : externDeclarations.values()) {
                sb.append(decl).append('\n');
            }
            sb.append('\n');
        }

        for (int i = 0; i < functionDefinitions.size(); i++) {
            if (i > 0) {
                sb.append('\n');
            }
            sb.append(functionDefinitions.get(i));
        }
        return sb.toString();
    }

    public static final class FunctionBuilder {
        private final String header;
        private final List<String> entryAllocas = new ArrayList<>();
        private String entryArcMarkLine = null;
        private final List<String> entryArcInits = new ArrayList<>();
        private final List<String> bodyLines = new ArrayList<>();
        private int tempCounter = 0;
        private int labelCounter = 0;
        private String currentBlock = "entry";
        private boolean terminated = false;

        public FunctionBuilder(String header) {
            this.header = header;
        }

        public String nextTemp() {
            return "%t" + (tempCounter++);
        }

        public String nextTemp(String hint) {
            return "%" + hint + "." + (tempCounter++);
        }

        public String nextLabel(String hint) {
            return hint + "." + (labelCounter++);
        }

        public String currentBlock() {
            return currentBlock;
        }

        public boolean isTerminated() {
            return terminated;
        }

        public String emitEntryAlloca(String llvmType, String hint) {
            String ptr = nextTemp(hint + ".addr");
            entryAllocas.add("  " + ptr + " = alloca " + llvmType);
            return ptr;
        }

        public void emit(String instruction) {
            if (terminated) {
                return;
            }
            bodyLines.add("  " + instruction);
        }

        public void emitTerminator(String instruction) {
            if (terminated) {
                return;
            }
            bodyLines.add("  " + instruction);
            terminated = true;
        }

        public void startBlock(String label) {
            bodyLines.add(label + ":");
            currentBlock = label;
            terminated = false;
        }

        public void setEntryArcMarkLine(String instruction) {
            this.entryArcMarkLine = "  " + instruction;
        }

        public void emitEntryArcInit(String instruction) {
            entryArcInits.add("  " + instruction);
        }

        String extractDefinedSymbolName() {
            int at = header.indexOf('@');
            if (at < 0) return null;
            int lp = header.indexOf('(', at + 1);
            if (lp < 0) return null;
            return header.substring(at + 1, lp).trim();
        }

        public String build() {
            StringBuilder sb = new StringBuilder();
            sb.append(header).append(" {\n");
            sb.append("entry:\n");
            for (String alloca : entryAllocas) {
                sb.append(alloca).append('\n');
            }
            if (entryArcMarkLine != null) {
                sb.append(entryArcMarkLine).append('\n');
            }
            for (String init : entryArcInits) {
                sb.append(init).append('\n');
            }
            for (String line : bodyLines) {
                sb.append(line).append('\n');
            }
            sb.append("}\n");
            return sb.toString();
        }
    }
}