package com.mar.compiler.codegen.llvm;

import com.mar.compiler.semantic.type.TargetPlatform;
import org.bytedeco.javacpp.BytePointer;
import org.bytedeco.javacpp.Pointer;
import org.bytedeco.llvm.LLVM.*;

import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.Objects;

import static org.bytedeco.llvm.global.LLVM.*;

public final class LlvmNativeBackend {

    private static volatile boolean initialized = false;

    public enum OptLevel {
        O0("default<O0>", LLVMCodeGenLevelNone),
        O1("default<O1>", LLVMCodeGenLevelLess),
        O2("default<O2>", LLVMCodeGenLevelDefault),
        O3("default<O3>", LLVMCodeGenLevelAggressive);

        private final String passPipeline;
        private final int codeGenLevel;

        OptLevel(String passPipeline, int codeGenLevel) {
            this.passPipeline = passPipeline;
            this.codeGenLevel = codeGenLevel;
        }
    }

    public static final class LlvmBackendException extends RuntimeException {
        public LlvmBackendException(String message) {
            super(message);
        }
    }

    public LlvmNativeBackend() {
        ensureInitialized();
    }

    private static void ensureInitialized() {
        if (!initialized) {
            synchronized (LlvmNativeBackend.class) {
                if (!initialized) {
                    LLVMInitializeNativeTarget();
                    LLVMInitializeNativeAsmPrinter();
                    LLVMInitializeNativeAsmParser();
                    initialized = true;
                }
            }
        }
    }

    public void verifyIr(String llvmIr) {
        Objects.requireNonNull(llvmIr, "llvmIr cannot be null");
        LLVMContextRef context = LLVMContextCreate();
        LLVMModuleRef module = null;
        try {
            module = parseModule(context, llvmIr);
            verifyModule(module);
        } finally {
            if (module != null && !module.isNull()) {
                LLVMDisposeModule(module);
            }
            LLVMContextDispose(context);
        }
    }

    public Path emitObjectFile(String llvmIr, Path outputObjectFile, OptLevel optLevel) {
        return emitObjectFile(llvmIr, outputObjectFile, optLevel, null);
    }

    public Path emitObjectFile(String llvmIr, Path outputObjectFile, OptLevel optLevel, TargetPlatform platform) {
        Objects.requireNonNull(llvmIr, "llvmIr cannot be null");
        Objects.requireNonNull(outputObjectFile, "outputObjectFile cannot be null");
        Objects.requireNonNull(optLevel, "optLevel cannot be null");

        LLVMContextRef context = LLVMContextCreate();
        LLVMModuleRef module = null;
        BytePointer triple = null;
        boolean tripleOwnedByLlvm = false;
        BytePointer cpu = null;
        BytePointer features = null;
        LLVMTargetMachineRef targetMachine = null;
        LLVMTargetDataRef dataLayout = null;

        try {
            module = parseModule(context, llvmIr);
            verifyModule(module);

            if (platform != null && platform.targetTriple() != null && !platform.targetTriple().isBlank()) {
                triple = new BytePointer(platform.targetTriple(), StandardCharsets.UTF_8);
            } else {
                triple = LLVMGetDefaultTargetTriple();
                tripleOwnedByLlvm = true;
            }
            LLVMSetTarget(module, triple);

            LLVMTargetRef target = new LLVMTargetRef();
            BytePointer errMsg = new BytePointer((Pointer) null);
            if (LLVMGetTargetFromTriple(triple, target, errMsg) != 0) {
                String msg = consumeMessage(errMsg);
                throw new LlvmBackendException("LLVMGetTargetFromTriple failed: " + msg);
            }

            cpu = LLVMGetHostCPUName();
            features = LLVMGetHostCPUFeatures();
            targetMachine = LLVMCreateTargetMachine(
                    target,
                    triple,
                    cpu,
                    features,
                    optLevel.codeGenLevel,
                    LLVMRelocDefault,
                    LLVMCodeModelDefault
            );
            if (targetMachine == null || targetMachine.isNull()) {
                throw new LlvmBackendException("LLVMCreateTargetMachine returned null.");
            }

            dataLayout = LLVMCreateTargetDataLayout(targetMachine);
            LLVMSetModuleDataLayout(module, dataLayout);

            if (optLevel != OptLevel.O0) {
                runOptimizationPasses(module, targetMachine, optLevel.passPipeline);
            }

            Path absPath = outputObjectFile.toAbsolutePath();
            BytePointer fileErr = new BytePointer((Pointer) null);
            try (BytePointer filename = new BytePointer(absPath.toString(), StandardCharsets.UTF_8)) {
                if (LLVMTargetMachineEmitToFile(targetMachine, module, filename, LLVMObjectFile, fileErr) != 0) {
                    String msg = consumeMessage(fileErr);
                    throw new LlvmBackendException("LLVMTargetMachineEmitToFile failed: " + msg);
                }
            }

            return absPath;
        } finally {
            if (dataLayout != null && !dataLayout.isNull()) {
                LLVMDisposeTargetData(dataLayout);
            }
            if (targetMachine != null && !targetMachine.isNull()) {
                LLVMDisposeTargetMachine(targetMachine);
            }
            disposeMessage(features);
            disposeMessage(cpu);
            if (tripleOwnedByLlvm) {
                disposeMessage(triple);
            } else if (triple != null) {
                triple.close();
            }
            if (module != null && !module.isNull()) {
                LLVMDisposeModule(module);
            }
            LLVMContextDispose(context);
        }
    }

    private LLVMModuleRef parseModule(LLVMContextRef context, String llvmIr) {
        byte[] bytes = llvmIr.getBytes(StandardCharsets.UTF_8);
        LLVMModuleRef module = new LLVMModuleRef();
        BytePointer errMsg = new BytePointer((Pointer) null);

        try (BytePointer data = new BytePointer(bytes);
             BytePointer name = new BytePointer("mar_module", StandardCharsets.UTF_8)) {
            // LLVMParseIRInContext assume a posse de memBuf (não chamar LLVMDisposeMemoryBuffer).
            LLVMMemoryBufferRef memBuf = LLVMCreateMemoryBufferWithMemoryRangeCopy(data, bytes.length, name);
            if (LLVMParseIRInContext(context, memBuf, module, errMsg) != 0) {
                String msg = consumeMessage(errMsg);
                throw new LlvmBackendException("Invalid LLVM IR: " + msg);
            }
        }
        return module;
    }

    private void verifyModule(LLVMModuleRef module) {
        BytePointer errMsg = new BytePointer((Pointer) null);
        if (LLVMVerifyModule(module, LLVMReturnStatusAction, errMsg) != 0) {
            String msg = consumeMessage(errMsg);
            throw new LlvmBackendException("LLVMVerifyModule failed: " + msg);
        }
        disposeMessage(errMsg);
    }

    private void runOptimizationPasses(LLVMModuleRef module, LLVMTargetMachineRef targetMachine, String pipeline) {
        LLVMPassBuilderOptionsRef options = LLVMCreatePassBuilderOptions();
        try (BytePointer passes = new BytePointer(pipeline, StandardCharsets.UTF_8)) {
            LLVMErrorRef err = LLVMRunPasses(module, passes, targetMachine, options);
            if (err != null && !err.isNull()) {
                BytePointer errStr = LLVMGetErrorMessage(err);
                String msg = errStr != null && !errStr.isNull() ? errStr.getString(StandardCharsets.UTF_8) : "unknown error";
                if (errStr != null && !errStr.isNull()) {
                    LLVMDisposeErrorMessage(errStr);
                }
                throw new LlvmBackendException("LLVMRunPasses('" + pipeline + "') failed: " + msg);
            }
        } finally {
            LLVMDisposePassBuilderOptions(options);
        }
    }

    private static String consumeMessage(BytePointer msg) {
        if (msg == null || msg.isNull()) {
            return "<no message>";
        }
        String text = msg.getString(StandardCharsets.UTF_8);
        LLVMDisposeMessage(msg);
        return text;
    }

    private static void disposeMessage(BytePointer msg) {
        if (msg != null && !msg.isNull()) {
            LLVMDisposeMessage(msg);
        }
    }
}