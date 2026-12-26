package com.mar.compiler.semantic.pass;

import com.mar.compiler.Position;
import com.mar.compiler.Token;
import com.mar.compiler.TokenType;
import com.mar.compiler.ast.Expression;
import com.mar.compiler.ast.concrete.expression.AsmExpression;
import com.mar.compiler.ast.concrete.expression.BinaryExpression;
import com.mar.compiler.ast.concrete.expression.IdentifierExpression;
import com.mar.compiler.ast.concrete.expression.LiteralExpression;
import com.mar.compiler.ast.concrete.expression.UnaryExpression;
import com.mar.compiler.ast.concrete.subnodes.AsmBinding;
import com.mar.compiler.semantic.diagnostic.DiagnosticBag;
import com.mar.compiler.semantic.model.DecodedLiteral;
import com.mar.compiler.semantic.model.SemanticModel;
import com.mar.compiler.semantic.symbol.FieldSymbol;
import com.mar.compiler.semantic.symbol.Symbol;
import com.mar.compiler.semantic.symbol.VariableSymbol;
import com.mar.compiler.semantic.type.*;

import java.math.BigInteger;
import java.util.*;

/**
 * Semantic validator and LLVM inline-assembly lowering planner for {@link AsmExpression}.
 * Package-private collaborator of {@link SemanticAnalyzer}.
 */
final class SemanticAsmAnalyzer {

    private static final boolean HOST_IS_X86;
    static {
        String arch = System.getProperty("os.arch", "").toLowerCase(Locale.ROOT);
        HOST_IS_X86 = arch.contains("amd64") || arch.contains("x86") || arch.contains("i386") || arch.contains("i686");
    }

    private static final Set<String> KNOWN_PHYSICAL_REGISTERS = buildRegisterSet();

    private static Set<String> buildRegisterSet() {
        Set<String> s = new HashSet<>(Arrays.asList(
                "rax", "rbx", "rcx", "rdx", "rsi", "rdi", "rbp", "rsp",
                "eax", "ebx", "ecx", "edx", "esi", "edi", "ebp", "esp",
                "ax", "bx", "cx", "dx", "si", "di", "bp", "sp",
                "al", "ah", "bl", "bh", "cl", "ch", "dl", "dh", "sil", "dil", "bpl", "spl"
        ));
        for (int i = 8; i <= 15; i++) {
            s.add("r" + i);
            s.add("r" + i + "d");
            s.add("r" + i + "w");
            s.add("r" + i + "b");
        }
        for (int i = 0; i <= 31; i++) {
            s.add("xmm" + i);
            s.add("ymm" + i);
            s.add("zmm" + i);
        }
        for (int i = 0; i <= 7; i++) {
            s.add("st" + i);
            s.add("mm" + i);
        }
        for (int i = 0; i <= 30; i++) {
            s.add("x" + i);
            s.add("w" + i);
        }
        for (int i = 0; i <= 31; i++) {
            s.add("v" + i);
            s.add("d" + i);
            s.add("s" + i);
            s.add("q" + i);
        }
        for (int i = 0; i <= 7; i++) s.add("a" + i);
        for (int i = 0; i <= 6; i++) s.add("t" + i);
        for (int i = 0; i <= 11; i++) s.add("s" + i);
        for (int i = 0; i <= 31; i++) s.add("f" + i);
        s.addAll(List.of("ra", "gp", "tp", "fp"));
        return Collections.unmodifiableSet(s);
    }

    private final SemanticAnalyzer sa;
    private final SemanticModel model;

    SemanticAsmAnalyzer(SemanticAnalyzer sa) {
        this.sa = sa;
        this.model = sa.model;
    }

    SemanticType analyze(AsmExpression expr, AnalysisContext context) {
        boolean hasErrors = false;

        boolean intelDialect = HOST_IS_X86;
        if (expr.dialect() != null) {
            SemanticType dType = sa.visitExpression(expr.dialect(), context.withExpectedType(StringSemanticType.INSTANCE));
            String dialectVal = resolveCompileTimeString(expr.dialect());
            if (!dType.isError()) {
                if (dialectVal == null) {
                    model.diagnostics().error("E3101", expr.dialect().pos(),
                            "Inline 'asm' dialect must be a compile-time constant string (\"intel\" or \"att\").");
                    hasErrors = true;
                } else if ("intel".equals(dialectVal)) {
                    intelDialect = true;
                } else if ("att".equals(dialectVal)) {
                    intelDialect = false;
                } else {
                    model.diagnostics().error("E3101", expr.dialect().pos(),
                            "Unsupported inline 'asm' dialect '" + dialectVal + "'; expected \"intel\" or \"att\".");
                    hasErrors = true;
                }
            } else {
                hasErrors = true;
            }
        }

        boolean alignStack = false;
        boolean noReturn = false;
        for (Token optTok : expr.options()) {
            String opt = unquoteIfString(optTok);
            if ("alignstack".equals(opt)) {
                alignStack = true;
            } else if ("noreturn".equals(opt)) {
                noReturn = true;
            } else {
                model.diagnostics().error("E3101", optTok.pos(),
                        "Unknown inline 'asm' option '" + opt + "'; expected 'alignstack' or 'noreturn'.");
                hasErrors = true;
            }
        }

        List<String> clobberConstraints = new ArrayList<>();
        boolean clobbersMemory = false;
        for (Token clobTok : expr.clobbers()) {
            String raw = unquoteIfString(clobTok);
            if (raw == null || raw.isEmpty()) {
                model.diagnostics().error("E3101", clobTok.pos(), "Empty clobber name in inline 'asm'.");
                hasErrors = true;
                continue;
            }
            String norm = raw.trim();
            if (norm.startsWith("~")) norm = norm.substring(1);
            if (norm.startsWith("{") && norm.endsWith("}") && norm.length() > 2) {
                norm = norm.substring(1, norm.length() - 1);
            }
            if ("memory".equals(norm)) {
                clobbersMemory = true;
            }
            clobberConstraints.add("~{" + norm + "}");
        }

        StringBuilder rawTemplate = new StringBuilder();
        for (int i = 0; i < expr.instructionBlocks().size(); i++) {
            Expression inst = expr.instructionBlocks().get(i);
            SemanticType iType = sa.visitExpression(inst, context.withoutCalleeAndExpectedType());
            if (iType.isError()) {
                hasErrors = true;
                continue;
            }
            if (iType != StringSemanticType.INSTANCE) {
                model.diagnostics().error("E3101", inst.pos(),
                        "Inline 'asm' instruction block must be a 'string' constant (got '" + iType.displayName() + "').");
                hasErrors = true;
                continue;
            }
            String text = resolveCompileTimeString(inst);
            if (text == null) {
                if (inst instanceof IdentifierExpression idExpr) {
                    Optional<Symbol> symOpt = model.getSymbol(idExpr);
                    boolean isConstStr = symOpt.map(s -> (s instanceof VariableSymbol v && v.isConst())
                            || (s instanceof FieldSymbol f && f.isConst())).orElse(false);
                    if (!isConstStr) {
                        model.diagnostics().error("E3101", inst.pos(),
                                "Inline 'asm' instruction identifier '" + idExpr.token().lexeme() + "' must be a 'const' string.");
                    } else {
                        model.diagnostics().error("E3101", inst.pos(),
                                "Inline 'asm' constant '" + idExpr.token().lexeme() + "' must be initialized with a compile-time string literal.");
                    }
                } else {
                    model.diagnostics().error("E3101", inst.pos(),
                            "Inline 'asm' instruction block must be a compile-time constant string.");
                }
                hasErrors = true;
                continue;
            }
            if (i > 0) rawTemplate.append('\n');
            rawTemplate.append(text);
        }

        Set<String> declaredNames = new HashSet<>();
        List<SemanticModel.AsmDirectOutput> directOutputs = new ArrayList<>();
        List<SemanticModel.AsmIndirectOperand> indirectOutputs = new ArrayList<>();
        List<SemanticModel.AsmIndirectOperand> indirectInputs = new ArrayList<>();
        List<SemanticModel.AsmDirectInput> directInputs = new ArrayList<>();

        SemanticType exprReturnType = PrimitiveType.VOID;
        if (expr.outputRegister() != null) {
            String outName = expr.outputRegister().lexeme();
            declaredNames.add(outName);
            if (expr.outputType() != null) {
                exprReturnType = sa.resolver(context).resolve(expr.outputType());
            } else {
                exprReturnType = PrimitiveType.ULONG;
            }
            if (exprReturnType.isVoid()) {
                model.diagnostics().error("E3101", expr.outputRegister().pos(),
                        "Inline 'asm' expression output cannot have type 'void'.");
                hasErrors = true;
            } else if (!exprReturnType.isError()) {
                String explicitC = decodeConstraintToken(expr.outputConstraint());
                String llvmC = buildDirectOutputConstraint(explicitC, outName, exprReturnType, expr.outputRegister().pos());
                if (llvmC == null) {
                    hasErrors = true;
                } else {
                    directOutputs.add(new SemanticModel.AsmDirectOutput(outName, llvmC, exprReturnType, null, true));
                }
            } else {
                hasErrors = true;
            }
        }

        record PendingInout(String name, String rawConstraint, SemanticType type, Expression target,
                            boolean isMemory, int directOutIndex) {}
        List<PendingInout> pendingInouts = new ArrayList<>();

        record PendingInput(String name, String rawConstraint, SemanticType type, Expression expr, Position pos) {}
        List<PendingInput> pendingInputs = new ArrayList<>();

        for (AsmBinding binding : expr.bindings()) {
            String pname = binding.placeholder().lexeme();
            if (!declaredNames.add(pname)) {
                model.diagnostics().error("E3101", binding.placeholder().pos(),
                        "Duplicate 'asm' placeholder binding '" + pname + "'.");
                hasErrors = true;
            }
            String rawC = decodeConstraintToken(binding.constraint());
            Expression targetExpr = binding.expression();

            if (binding.direction() == AsmBinding.Direction.OUT) {
                sa.markRootLocalInitialized(targetExpr, context);
                SemanticType tType = sa.visitExpression(targetExpr, context.withWriteOnlyTarget(true));
                if (tType.isError()) {
                    hasErrors = true;
                    continue;
                }
                if (!sa.isModifiableLValue(targetExpr, context)) {
                    model.diagnostics().error("E3030", targetExpr.pos(),
                            "Inline 'asm' output target for '" + pname + "' must be a modifiable lvalue.");
                    hasErrors = true;
                    continue;
                }
                sa.markTargetVariableMutated(targetExpr, context);
                if (isMemoryConstraint(rawC)) {
                    if (!sa.isAddressableLValue(targetExpr, context, true)) {
                        model.diagnostics().error("E3014", targetExpr.pos(),
                                "Inline 'asm' memory output '" + pname + "' requires an addressable lvalue.");
                        hasErrors = true;
                        continue;
                    }
                    indirectOutputs.add(new SemanticModel.AsmIndirectOperand(pname, normalizeMemoryOutputConstraint(rawC), tType, targetExpr));
                } else {
                    String llvmC = buildDirectOutputConstraint(rawC, pname, tType, binding.pos());
                    if (llvmC == null) {
                        hasErrors = true;
                    } else {
                        directOutputs.add(new SemanticModel.AsmDirectOutput(pname, llvmC, tType, targetExpr, false));
                    }
                }
            } else if (binding.direction() == AsmBinding.Direction.INOUT) {
                SemanticType tType = sa.visitExpression(targetExpr, context.withoutCalleeAndExpectedType());
                if (tType.isError()) {
                    hasErrors = true;
                    continue;
                }
                if (!sa.isModifiableLValue(targetExpr, context)) {
                    model.diagnostics().error("E3030", targetExpr.pos(),
                            "Inline 'asm' inout target for '" + pname + "' must be a modifiable lvalue.");
                    hasErrors = true;
                    continue;
                }
                sa.markTargetVariableMutated(targetExpr, context);
                if (isMemoryConstraint(rawC)) {
                    if (!sa.isAddressableLValue(targetExpr, context, true)) {
                        model.diagnostics().error("E3014", targetExpr.pos(),
                                "Inline 'asm' memory inout '" + pname + "' requires an addressable lvalue.");
                        hasErrors = true;
                        continue;
                    }
                    indirectOutputs.add(new SemanticModel.AsmIndirectOperand(pname, normalizeMemoryOutputConstraint(rawC), tType, targetExpr));
                    pendingInouts.add(new PendingInout(pname, rawC, tType, targetExpr, true, -1));
                } else {
                    String stripped = stripPlusPrefix(rawC);
                    String llvmC = buildDirectOutputConstraint(stripped, pname, tType, binding.pos());
                    if (llvmC == null) {
                        hasErrors = true;
                    } else {
                        int outIdx = directOutputs.size();
                        directOutputs.add(new SemanticModel.AsmDirectOutput(pname, llvmC, tType, targetExpr, false));
                        pendingInouts.add(new PendingInout(pname, rawC, tType, targetExpr, false, outIdx));
                    }
                }
            } else {
                SemanticType vType = sa.visitExpression(targetExpr, context.withoutCalleeAndExpectedType());
                if (vType.isError()) {
                    hasErrors = true;
                    continue;
                }
                if (isMemoryConstraint(rawC)) {
                    if (!sa.isAddressableLValue(targetExpr, context, false)) {
                        model.diagnostics().error("E3014", targetExpr.pos(),
                                "Inline 'asm' memory input '" + pname + "' requires an addressable lvalue.");
                        hasErrors = true;
                        continue;
                    }
                    indirectInputs.add(new SemanticModel.AsmIndirectOperand(pname, normalizeMemoryInputConstraint(rawC), vType, targetExpr));
                } else {
                    pendingInputs.add(new PendingInput(pname, rawC, vType, targetExpr, binding.pos()));
                }
            }
        }

        for (PendingInput pi : pendingInputs) {
            BigInteger immVal = null;
            String llvmC;
            if (isImmediateConstraint(pi.rawConstraint())) {
                immVal = extractAnyIntConstant(pi.expr());
                if (immVal == null || !pi.type().isInteger()) {
                    model.diagnostics().error("E3101", pi.expr().pos(),
                            "Inline 'asm' immediate constraint '" + pi.rawConstraint() + "' for '" + pi.name()
                                    + "' requires a compile-time integer constant.");
                    hasErrors = true;
                    continue;
                }
                llvmC = pi.rawConstraint();
            } else {
                llvmC = buildDirectInputConstraint(pi.rawConstraint(), pi.name(), pi.type(), pi.pos());
                if (llvmC == null) {
                    hasErrors = true;
                    continue;
                }
            }
            directInputs.add(new SemanticModel.AsmDirectInput(pi.name(), llvmC, pi.type(), pi.expr(), immVal));
        }

        for (PendingInout pio : pendingInouts) {
            if (pio.isMemory()) {
                indirectInputs.add(new SemanticModel.AsmIndirectOperand(
                        "__inout_in_" + pio.name(),
                        normalizeMemoryInputConstraint(pio.rawConstraint()),
                        pio.type(),
                        pio.target()
                ));
            } else {
                directInputs.add(new SemanticModel.AsmDirectInput(
                        "__inout_in_" + pio.name(),
                        Integer.toString(pio.directOutIndex()),
                        pio.type(),
                        pio.target(),
                        null
                ));
            }
        }

        Map<String, Integer> operandIndices = new LinkedHashMap<>();
        List<String> allConstraints = new ArrayList<>();
        int idx = 0;
        for (SemanticModel.AsmDirectOutput o : directOutputs) {
            operandIndices.put(o.name(), idx++);
            allConstraints.add(o.llvmConstraint());
        }
        for (SemanticModel.AsmIndirectOperand io : indirectOutputs) {
            operandIndices.put(io.name(), idx++);
            allConstraints.add(io.llvmConstraint());
        }
        for (SemanticModel.AsmIndirectOperand ii : indirectInputs) {
            if (!ii.name().startsWith("__inout_in_")) {
                operandIndices.put(ii.name(), idx);
            }
            idx++;
            allConstraints.add(ii.llvmConstraint());
        }
        for (SemanticModel.AsmDirectInput di : directInputs) {
            if (!di.name().startsWith("__inout_in_")) {
                operandIndices.put(di.name(), idx);
            }
            idx++;
            allConstraints.add(di.llvmConstraint());
        }
        allConstraints.addAll(clobberConstraints);

        String loweredTemplate = lowerTemplate(rawTemplate.toString(), operandIndices, expr.pos());
        if (loweredTemplate == null) {
            hasErrors = true;
        }

        boolean sideEffect = expr.isVolatile()
                || (directOutputs.isEmpty() && indirectOutputs.isEmpty())
                || clobbersMemory
                || noReturn;

        if (!hasErrors) {
            model.recordAsmPlan(expr, new SemanticModel.AsmPlan(
                    loweredTemplate,
                    String.join(",", allConstraints),
                    exprReturnType,
                    sideEffect,
                    alignStack,
                    intelDialect,
                    noReturn,
                    directOutputs,
                    indirectOutputs,
                    indirectInputs,
                    directInputs
            ));
        }

        return exprReturnType;
    }

    private String lowerTemplate(String raw, Map<String, Integer> operandIndices, Position errPos) {
        StringBuilder out = new StringBuilder(raw.length() + 16);
        boolean ok = true;
        int i = 0;
        int n = raw.length();
        while (i < n) {
            char c = raw.charAt(i);
            if (c == '{') {
                if (i + 1 < n && raw.charAt(i + 1) == '{') {
                    out.append('{');
                    i += 2;
                    continue;
                }
                int end = raw.indexOf('}', i + 1);
                if (end < 0) {
                    out.append(c);
                    i++;
                    continue;
                }
                String inner = raw.substring(i + 1, end).trim();
                String name = inner;
                String mod = null;
                int colon = inner.indexOf(':');
                if (colon >= 0) {
                    name = inner.substring(0, colon).trim();
                    mod = inner.substring(colon + 1).trim();
                }
                if (!name.isEmpty() && isIdent(name)) {
                    Integer opIdx = operandIndices.get(name);
                    if (opIdx == null) {
                        model.diagnostics().error("E3101", errPos,
                                "Undefined 'asm' placeholder '{" + name + "}' missing from 'with' clause.");
                        ok = false;
                    } else if (mod != null && !mod.isEmpty()) {
                        out.append("${").append(opIdx).append(':').append(mod).append('}');
                    } else {
                        out.append('$').append(opIdx);
                    }
                    i = end + 1;
                    continue;
                }
                out.append(c);
                i++;
            } else if (c == '}') {
                if (i + 1 < n && raw.charAt(i + 1) == '}') {
                    out.append('}');
                    i += 2;
                } else {
                    out.append('}');
                    i++;
                }
            } else if (c == '$') {
                out.append("$$");
                i++;
            } else {
                out.append(c);
                i++;
            }
        }
        return ok ? out.toString() : null;
    }

    private String buildDirectOutputConstraint(String explicitC, String name, SemanticType type, Position pos) {
        if (explicitC != null) {
            String c = explicitC.trim();
            if (c.isEmpty()) {
                model.diagnostics().error("E3101", pos, "Empty output constraint for '" + name + "'.");
                return null;
            }
            if (!c.startsWith("=")) {
                c = "=" + c;
            }
            if (!isDirectScalarRegisterType(type)) {
                model.diagnostics().error("E3101", pos,
                        "Inline 'asm' register output '" + name + "' cannot have non-scalar type '"
                                + type.displayName() + "'; pass a pointer or use memory constraint \"=m\".");
                return null;
            }
            return c;
        }
        if (!isDirectScalarRegisterType(type)) {
            model.diagnostics().error("E3101", pos,
                    "Inline 'asm' register output '" + name + "' cannot have non-scalar type '"
                            + type.displayName() + "'; pass a pointer or use memory constraint \"=m\".");
            return null;
        }
        if (KNOWN_PHYSICAL_REGISTERS.contains(name)) {
            return "={" + name + "}";
        }
        return "=" + defaultRegisterClass(type);
    }

    private String buildDirectInputConstraint(String explicitC, String name, SemanticType type, Position pos) {
        if (explicitC != null) {
            String c = explicitC.trim();
            if (c.isEmpty()) {
                model.diagnostics().error("E3101", pos, "Empty input constraint for '" + name + "'.");
                return null;
            }
            if (!isDirectScalarRegisterType(type)) {
                model.diagnostics().error("E3101", pos,
                        "Inline 'asm' register input '" + name + "' cannot have non-scalar type '"
                                + type.displayName() + "'; pass a pointer or use memory constraint \"m\".");
                return null;
            }
            return c;
        }
        if (!isDirectScalarRegisterType(type)) {
            model.diagnostics().error("E3101", pos,
                    "Inline 'asm' register input '" + name + "' cannot have non-scalar type '"
                            + type.displayName() + "'; pass a pointer or use memory constraint \"m\".");
            return null;
        }
        if (KNOWN_PHYSICAL_REGISTERS.contains(name)) {
            return "{" + name + "}";
        }
        return defaultRegisterClass(type);
    }

    private static String defaultRegisterClass(SemanticType type) {
        if (type.isFloating()) {
            return HOST_IS_X86 ? "x" : "w";
        }
        return "r";
    }

    private static boolean isDirectScalarRegisterType(SemanticType type) {
        if (type instanceof PrimitiveType p) {
            return p != PrimitiveType.VOID && p != PrimitiveType.DECIMAL;
        }
        if (type instanceof PointerSemanticType
                || type instanceof FunctionSemanticType
                || type == ObjectSemanticType.INSTANCE
                || type instanceof DummySemanticType) {
            return true;
        }
        if (type instanceof ManagedRefSemanticType(SemanticType inner)) {
            return !(inner instanceof FunctionSemanticType);
        }
        if (type instanceof CompositeSemanticType comp) {
            return comp.isClass() || comp.isEnum() || comp.isDummy();
        }
        return false;
    }

    private static boolean isMemoryConstraint(String rawC) {
        if (rawC == null) return false;
        String c = rawC.trim();
        return "m".equals(c) || "*m".equals(c) || "=m".equals(c) || "=*m".equals(c)
                || "+m".equals(c) || "+*m".equals(c) || "=&m".equals(c) || "=&*m".equals(c);
    }

    private static String normalizeMemoryOutputConstraint(String rawC) {
        return rawC != null && rawC.contains("&") ? "=&*m" : "=*m";
    }

    private static String normalizeMemoryInputConstraint(String rawC) {
        return "*m";
    }

    private static boolean isImmediateConstraint(String rawC) {
        if (rawC == null) return false;
        String c = rawC.trim();
        return "i".equals(c) || "n".equals(c) || "I".equals(c) || "J".equals(c) || "K".equals(c) || "N".equals(c);
    }

    private static String stripPlusPrefix(String rawC) {
        if (rawC == null) return null;
        String c = rawC.trim();
        return c.startsWith("+") ? c.substring(1) : c;
    }

    private static boolean isIdent(String s) {
        if (s.isEmpty() || !(Character.isLetter(s.charAt(0)) || s.charAt(0) == '_')) return false;
        for (int i = 1; i < s.length(); i++) {
            char c = s.charAt(i);
            if (!(Character.isLetterOrDigit(c) || c == '_')) return false;
        }
        return true;
    }

    private String decodeConstraintToken(Token tok) {
        if (tok == null) return null;
        DiagnosticBag tmp = new DiagnosticBag();
        LiteralDecoder.DecodeResult dec = LiteralDecoder.decode(tok, tmp);
        if (!tmp.hasErrors() && dec.decoded() instanceof DecodedLiteral.StringLiteral sl) {
            return sl.value();
        }
        return null;
    }

    private String unquoteIfString(Token tok) {
        if (tok.type() == TokenType.STRING_LIT) {
            return decodeConstraintToken(tok);
        }
        return tok.lexeme();
    }

    String resolveCompileTimeString(Expression expr) {
        if (expr == null) return null;
        if (expr instanceof LiteralExpression lit && lit.token().type() == TokenType.STRING_LIT) {
            return decodeConstraintToken(lit.token());
        }
        if (expr instanceof BinaryExpression bin) {
            Optional<String> folded = model.getFoldedString(bin);
            if (folded.isPresent()) return folded.get();
        }
        if (expr instanceof IdentifierExpression idExpr) {
            Optional<Symbol> sym = model.getSymbol(idExpr);
            if (sym.isPresent()) {
                return model.getConstStringValue(sym.get()).orElse(null);
            }
        }
        return null;
    }

    private static BigInteger extractAnyIntConstant(Expression expr) {
        if (expr instanceof LiteralExpression lit) {
            TokenType t = lit.token().type();
            if (t == TokenType.INT_LIT || t == TokenType.INT_HEX_LIT
                    || t == TokenType.INT_BIN_LIT || t == TokenType.INT_OCTAL_LIT) {
                DiagnosticBag tmp = new DiagnosticBag();
                LiteralDecoder.DecodeResult dec = LiteralDecoder.decode(lit.token(), tmp);
                if (!tmp.hasErrors() && dec.decoded() instanceof DecodedLiteral.IntLiteral il) {
                    return il.value();
                }
            }
        } else if (expr instanceof UnaryExpression u) {
            BigInteger inner = extractAnyIntConstant(u.operand());
            if (inner == null) return null;
            if (u.operator().type() == TokenType.DASH) return inner.negate();
            if (u.operator().type() == TokenType.PLUS) return inner;
        }
        return null;
    }
}
