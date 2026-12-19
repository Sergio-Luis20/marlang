package com.mar.compiler.semantic.type;

import com.mar.compiler.Position;
import com.mar.compiler.TokenType;
import com.mar.compiler.semantic.model.ModuleId;
import com.mar.compiler.semantic.symbol.FieldSymbol;
import com.mar.compiler.semantic.symbol.FunctionSymbol;

import java.util.*;

public final class CompositeSemanticType implements SemanticType {

    public enum Kind {
        STRUCT,
        UNION
    }

    private final String name;
    private final Kind kind;
    private final Set<TokenType> modifiers;
    private final Position declarationPos;

    private final List<FieldSymbol> instanceFields = new ArrayList<>();
    private final List<FieldSymbol> staticFields = new ArrayList<>();
    private final Map<String, FieldSymbol> fieldsByName = new LinkedHashMap<>();
    private final List<FunctionSymbol> constructors = new ArrayList<>();
    private final Map<String, List<FunctionSymbol>> instanceMethods = new LinkedHashMap<>();
    private final Map<String, List<FunctionSymbol>> staticMethods = new LinkedHashMap<>();

    private long sizeBytes = -1;
    private long alignBytes = -1;
    private boolean layoutComputed = false;
    private boolean layoutInvalid = false;
    private boolean hasInstanceFieldInitializers = false;
    private ModuleId ownerModule = ModuleId.ANONYMOUS;

    public CompositeSemanticType(String name, Kind kind, Set<TokenType> modifiers, Position declarationPos) {
        this.name = Objects.requireNonNull(name, "name cannot be null");
        this.kind = Objects.requireNonNull(kind, "kind cannot be null");
        this.modifiers = Collections.unmodifiableSet(
                modifiers.isEmpty() ? EnumSet.noneOf(TokenType.class) : EnumSet.copyOf(modifiers)
        );
        this.declarationPos = Objects.requireNonNull(declarationPos, "declarationPos cannot be null");
    }

    public String name() {
        return name;
    }

    public Kind kind() {
        return kind;
    }

    public boolean isStruct() {
        return kind == Kind.STRUCT;
    }

    public boolean isUnion() {
        return kind == Kind.UNION;
    }

    public Set<TokenType> modifiers() {
        return modifiers;
    }

    public Position declarationPos() {
        return declarationPos;
    }

    public ModuleId ownerModule() {
        return ownerModule;
    }

    public void setOwnerModule(ModuleId ownerModule) {
        this.ownerModule = Objects.requireNonNull(ownerModule, "ownerModule cannot be null");
    }

    public boolean hasInstanceFieldInitializers() {
        return hasInstanceFieldInitializers;
    }

    public void markHasInstanceFieldInitializers() {
        this.hasInstanceFieldInitializers = true;
    }

    @Override
    public String displayName() {
        return name;
    }

    @Override
    public boolean isNullable() {
        return false;
    }

    public String llvmTypeName() {
        StringBuilder sb = new StringBuilder(isStruct() ? "%struct." : "%union.");
        sb.append(ownerModule.manglePrefix());
        for (int i = 0; i < name.length(); i++) {
            char ch = name.charAt(i);
            if ((ch >= 'a' && ch <= 'z') || (ch >= 'A' && ch <= 'Z')
                    || (ch >= '0' && ch <= '9') || ch == '_') {
                sb.append(ch);
            } else {
                sb.append(String.format("u%04x", (int) ch));
            }
        }
        return sb.toString();
    }

    public boolean addField(FieldSymbol field) {
        if (fieldsByName.putIfAbsent(field.name(), field) != null) {
            return false;
        }
        if (field.isStatic()) {
            staticFields.add(field);
        } else {
            instanceFields.add(field);
        }
        return true;
    }

    public Optional<FieldSymbol> resolveField(String fieldName) {
        return Optional.ofNullable(fieldsByName.get(fieldName));
    }

    public List<FieldSymbol> instanceFields() {
        return Collections.unmodifiableList(instanceFields);
    }

    public List<FieldSymbol> staticFields() {
        return Collections.unmodifiableList(staticFields);
    }

    public boolean addConstructor(FunctionSymbol constructor) {
        for (FunctionSymbol existing : constructors) {
            if (existing.hasSameParameterSignature(constructor)) {
                return false;
            }
        }
        constructors.add(constructor);
        return true;
    }

    public List<FunctionSymbol> constructors() {
        return Collections.unmodifiableList(constructors);
    }

    public boolean addMethod(FunctionSymbol method, boolean isStatic) {
        Map<String, List<FunctionSymbol>> target = isStatic ? staticMethods : instanceMethods;
        List<FunctionSymbol> overloads = target.computeIfAbsent(method.name(), _ -> new ArrayList<>());
        for (FunctionSymbol existing : overloads) {
            if (existing.hasSameParameterSignature(method)) {
                return false;
            }
        }
        overloads.add(method);
        return true;
    }

    public List<FunctionSymbol> resolveInstanceMethods(String methodName) {
        List<FunctionSymbol> list = instanceMethods.get(methodName);
        return list == null ? List.of() : List.copyOf(list);
    }

    public List<FunctionSymbol> resolveStaticMethods(String methodName) {
        List<FunctionSymbol> list = staticMethods.get(methodName);
        return list == null ? List.of() : List.copyOf(list);
    }

    public Optional<FunctionSymbol> findExactInstanceMethod(String methodName, List<SemanticType> paramTypes) {
        for (FunctionSymbol fn : resolveInstanceMethods(methodName)) {
            if (!fn.isVariadic() && fn.signature().parameterTypes().equals(paramTypes)) {
                return Optional.of(fn);
            }
        }
        return Optional.empty();
    }

    public void setLayout(long sizeBytes, long alignBytes) {
        this.sizeBytes = sizeBytes;
        this.alignBytes = alignBytes;
        this.layoutComputed = true;
        this.layoutInvalid = false;
    }

    public void markLayoutInvalid() {
        this.layoutComputed = true;
        this.layoutInvalid = true;
    }

    public boolean isLayoutComputed() {
        return layoutComputed;
    }

    public boolean isLayoutInvalid() {
        return layoutInvalid;
    }

    public long sizeBytes() {
        return sizeBytes;
    }

    public long alignBytes() {
        return alignBytes;
    }

    public boolean isCApiCompatible() {
        if (layoutInvalid) {
            return false;
        }
        for (FieldSymbol field : instanceFields) {
            if (!TypeCompatibility.isCApiCompatible(field.type(), false, false)) {
                return false;
            }
        }
        return true;
    }

    @Override
    public String toString() {
        return (isStruct() ? "struct " : "union ") + name;
    }
}