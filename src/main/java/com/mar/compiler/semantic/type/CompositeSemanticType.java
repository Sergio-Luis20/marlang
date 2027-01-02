package com.mar.compiler.semantic.type;

import com.mar.compiler.Position;
import com.mar.compiler.TokenType;
import com.mar.compiler.semantic.model.GenericFunctionTemplate;
import com.mar.compiler.semantic.model.GenericTypeTemplate;
import com.mar.compiler.semantic.model.MangleCodec;
import com.mar.compiler.semantic.model.ModuleId;
import com.mar.compiler.semantic.symbol.FieldSymbol;
import com.mar.compiler.semantic.symbol.FunctionSymbol;

import java.math.BigInteger;
import java.util.*;

public final class CompositeSemanticType implements SemanticType {

    public enum Kind {
        STRUCT,
        UNION,
        CLASS,
        INTERFACE,
        ANNOTATION,
        ENUM,
        DUMMY
    }

    public static final class PropertyInfo {
        private final String name;
        private final SemanticType type;
        private final Set<TokenType> modifiers;
        private final Position declarationPos;
        private final CompositeSemanticType owner;
        private final boolean isStatic;
        private final FunctionSymbol getter;
        private final FunctionSymbol setter;
        private final FieldSymbol backingField;
        private final boolean autoGetOnly;

        public PropertyInfo(
                String name,
                SemanticType type,
                Set<TokenType> modifiers,
                Position declarationPos,
                CompositeSemanticType owner,
                boolean isStatic,
                FunctionSymbol getter,
                FunctionSymbol setter,
                FieldSymbol backingField,
                boolean autoGetOnly
        ) {
            this.name = Objects.requireNonNull(name, "name cannot be null");
            this.type = Objects.requireNonNull(type, "type cannot be null");
            this.modifiers = Collections.unmodifiableSet(
                    modifiers.isEmpty() ? EnumSet.noneOf(TokenType.class) : EnumSet.copyOf(modifiers)
            );
            this.declarationPos = Objects.requireNonNull(declarationPos, "declarationPos cannot be null");
            this.owner = Objects.requireNonNull(owner, "owner cannot be null");
            this.isStatic = isStatic;
            this.getter = getter;
            this.setter = setter;
            this.backingField = backingField;
            this.autoGetOnly = autoGetOnly;
        }

        public String name() { return name; }
        public SemanticType type() { return type; }
        public Set<TokenType> modifiers() { return modifiers; }
        public Position declarationPos() { return declarationPos; }
        public CompositeSemanticType owner() { return owner; }
        public boolean isStatic() { return isStatic; }
        public Optional<FunctionSymbol> getter() { return Optional.ofNullable(getter); }
        public Optional<FunctionSymbol> setter() { return Optional.ofNullable(setter); }
        public Optional<FieldSymbol> backingField() { return Optional.ofNullable(backingField); }
        public boolean hasGetter() { return getter != null; }
        public boolean hasSetter() { return setter != null; }
        public boolean hasBackingField() { return backingField != null; }
        public boolean isAutoGetOnly() { return autoGetOnly; }

        public static String getterMethodName(String propName) {
            return "$get$" + propName;
        }

        public static String setterMethodName(String propName) {
            return "$set$" + propName;
        }

        public static String backingFieldName(String propName) {
            return "$field$" + propName;
        }
    }

    public static final class EnumVariantInfo {
        private final String name;
        private final int ordinal;
        private final BigInteger value;
        private final Position declarationPos;
        private final List<FieldSymbol> fields = new ArrayList<>();
        private final Map<String, FieldSymbol> fieldsByName = new LinkedHashMap<>();
        private final Map<String, List<FunctionSymbol>> methodOverrides = new LinkedHashMap<>();

        public EnumVariantInfo(String name, int ordinal, BigInteger value, Position declarationPos) {
            this.name = Objects.requireNonNull(name, "name cannot be null");
            this.ordinal = ordinal;
            this.value = Objects.requireNonNull(value, "value cannot be null");
            this.declarationPos = Objects.requireNonNull(declarationPos, "declarationPos cannot be null");
        }

        public String name() { return name; }
        public int ordinal() { return ordinal; }
        public BigInteger value() { return value; }
        public Position declarationPos() { return declarationPos; }

        public boolean addField(FieldSymbol field) {
            if (fieldsByName.putIfAbsent(field.name(), field) != null) {
                return false;
            }
            fields.add(field);
            return true;
        }

        public Optional<FieldSymbol> resolveField(String fieldName) {
            return Optional.ofNullable(fieldsByName.get(fieldName));
        }

        public List<FieldSymbol> fields() {
            return Collections.unmodifiableList(fields);
        }

        public boolean addMethodOverride(FunctionSymbol method) {
            List<FunctionSymbol> overloads = methodOverrides.computeIfAbsent(method.name(), _ -> new ArrayList<>());
            for (FunctionSymbol existing : overloads) {
                if (existing.hasSameParameterSignature(method)) {
                    return false;
                }
            }
            overloads.add(method);
            return true;
        }

        public Optional<FunctionSymbol> findMethodOverride(FunctionSymbol baseMethod) {
            List<FunctionSymbol> list = methodOverrides.get(baseMethod.name());
            if (list == null) {
                return Optional.empty();
            }
            for (FunctionSymbol m : list) {
                if (m.hasSameParameterSignature(baseMethod)) {
                    return Optional.of(m);
                }
            }
            return Optional.empty();
        }

        public List<FunctionSymbol> allMethodOverrides() {
            List<FunctionSymbol> all = new ArrayList<>();
            for (List<FunctionSymbol> group : methodOverrides.values()) {
                all.addAll(group);
            }
            return Collections.unmodifiableList(all);
        }
    }

    private final String name;
    private final Kind kind;
    private final Set<TokenType> modifiers;
    private final Position declarationPos;

    private CompositeSemanticType superClass;
    private final List<CompositeSemanticType> interfaces = new ArrayList<>();
    private final List<CompositeSemanticType> permittedSubtypes = new ArrayList<>();
    private volatile boolean hasKnownSubclasses;

    private final List<FieldSymbol> instanceFields = new ArrayList<>();
    private final List<FieldSymbol> staticFields = new ArrayList<>();
    private final Map<String, FieldSymbol> fieldsByName = new LinkedHashMap<>();
    private final List<FunctionSymbol> constructors = new ArrayList<>();
    private final Map<String, List<FunctionSymbol>> instanceMethods = new LinkedHashMap<>();
    private final Map<String, List<FunctionSymbol>> staticMethods = new LinkedHashMap<>();
    private final Map<String, List<FunctionSymbol>> unsafeInstanceMethods = new LinkedHashMap<>();
    private final Map<String, List<FunctionSymbol>> unsafeStaticMethods = new LinkedHashMap<>();
    private final Map<String, List<GenericFunctionTemplate>> genericInstanceMethods = new LinkedHashMap<>();
    private final Map<String, List<GenericFunctionTemplate>> genericStaticMethods = new LinkedHashMap<>();
    private GenericTypeTemplate genericTemplate;
    private List<SemanticType> genericTypeArguments = List.of();
    private final Map<String, PropertyInfo> propertiesByName = new LinkedHashMap<>();
    private final Set<FieldSymbol> exposedFields = Collections.newSetFromMap(new IdentityHashMap<>());
    private final Set<PropertyInfo> exposedProperties = Collections.newSetFromMap(new IdentityHashMap<>());
    private final Set<FunctionSymbol> exposedMethods = Collections.newSetFromMap(new IdentityHashMap<>());

    private final Map<FieldSymbol, Set<TokenType>> recordComponentAccessorModifiers = new IdentityHashMap<>();
    private FunctionSymbol synthesizedCanonicalConstructor;
    private final Map<FunctionSymbol, FieldSymbol> synthesizedAccessors = new LinkedHashMap<>();
    private FunctionSymbol synthesizedEquals;
    private FunctionSymbol synthesizedHashCode;
    private FunctionSymbol synthesizedToString;

    private PrimitiveType enumBackingType = PrimitiveType.INT;
    private final List<EnumVariantInfo> enumVariants = new ArrayList<>();
    private final Map<String, EnumVariantInfo> enumVariantsByName = new LinkedHashMap<>();
    private boolean enumValuesSequential = true;
    private FunctionSymbol synthesizedEnumName;
    private FunctionSymbol synthesizedEnumOrdinal;
    private FunctionSymbol synthesizedEnumValue;
    private FunctionSymbol synthesizedEnumCompareTo;
    private FunctionSymbol synthesizedEnumValues;
    private FunctionSymbol synthesizedEnumValueOf;

    private long sizeBytes = -1;
    private long alignBytes = -1;
    private boolean layoutComputed = false;
    private boolean layoutInvalid = false;
    private boolean hasInstanceFieldInitializers = false;
    private boolean builtin = false;
    private Set<String> annotationTargets = Set.of();
    private String annotationRetention = "BINARY";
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

    public boolean isClass() {
        return kind == Kind.CLASS;
    }

    public boolean isInterface() {
        return kind == Kind.INTERFACE;
    }

    public boolean isAnnotation() {
        return kind == Kind.ANNOTATION;
    }

    public boolean isEnum() {
        return kind == Kind.ENUM;
    }

    public boolean isDummy() {
        return kind == Kind.DUMMY;
    }

    public boolean isReferenceType() {
        return kind == Kind.CLASS || kind == Kind.INTERFACE || kind == Kind.DUMMY;
    }

    public boolean isValueType() {
        return kind == Kind.STRUCT || kind == Kind.UNION || kind == Kind.ENUM;
    }

    public boolean isAbstract() {
        return kind == Kind.INTERFACE || modifiers.contains(TokenType.KW_ABSTRACT);
    }

    public boolean isSealed() {
        return modifiers.contains(TokenType.KW_SEALED);
    }

    public boolean hasKnownSubclasses() {
        return hasKnownSubclasses;
    }

    public void markHasKnownSubclasses() {
        this.hasKnownSubclasses = true;
    }

    /**
     * Returns {@code true} when this type is a concrete {@code sealed} leaf class that cannot
     * be subclassed in this module (no declared subclasses or {@code permits}) or any other module.
     */
    public boolean isEffectivelyFinalClass() {
        return isClass()
                && !isAbstract()
                && isSealed()
                && permittedSubtypes.isEmpty()
                && !hasKnownSubclasses
                && (genericTemplate == null || !genericTemplate.hasKnownSubclasses());
    }

    public boolean isNonSealed() {
        return modifiers.contains(TokenType.KW_NONSEALED);
    }

    public boolean isRecord() {
        return modifiers.contains(TokenType.KW_RECORD);
    }

    private boolean packed;

    public void markPacked() {
        this.packed = true;
    }

    public boolean isPacked() {
        return packed;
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

    public boolean isBuiltin() {
        return builtin;
    }

    public void setAnnotationTargets(Set<String> targets) {
        this.annotationTargets = targets == null || targets.isEmpty() ? Set.of() : Set.copyOf(targets);
    }

    public Set<String> annotationTargets() {
        return annotationTargets;
    }

    public void setAnnotationRetention(String retention) {
        if (retention != null && !retention.isEmpty()) {
            this.annotationRetention = retention;
        }
    }

    public String annotationRetention() {
        return annotationRetention;
    }

    public void markBuiltin() {
        this.builtin = true;
    }

    // ==================== Hierarchy (extends / implements / permits) ====================

    public Optional<CompositeSemanticType> superClass() {
        return Optional.ofNullable(superClass);
    }

    public void setSuperClass(CompositeSemanticType superClass) {
        this.superClass = superClass;
    }

    public List<CompositeSemanticType> interfaces() {
        return Collections.unmodifiableList(interfaces);
    }

    public boolean addInterface(CompositeSemanticType iface) {
        for (CompositeSemanticType existing : interfaces) {
            if (existing == iface) {
                return false;
            }
        }
        interfaces.add(iface);
        return true;
    }

    public List<CompositeSemanticType> permittedSubtypes() {
        return Collections.unmodifiableList(permittedSubtypes);
    }

    public boolean addPermittedSubtype(CompositeSemanticType subtype) {
        for (CompositeSemanticType existing : permittedSubtypes) {
            if (existing == subtype) {
                return false;
            }
        }
        permittedSubtypes.add(subtype);
        return true;
    }

    public boolean isSubtypeOf(CompositeSemanticType target) {
        if (this.equals(target)) {
            return true;
        }
        return isSubtypeOf(target, Collections.newSetFromMap(new IdentityHashMap<>()));
    }

    private boolean isSubtypeOf(CompositeSemanticType target, Set<CompositeSemanticType> visited) {
        if (!visited.add(this)) {
            return false;
        }
        if (superClass != null) {
            if (superClass.equals(target) || superClass.isSubtypeOf(target, visited)) {
                return true;
            }
        }
        for (CompositeSemanticType iface : interfaces) {
            if (iface.equals(target) || iface.isSubtypeOf(target, visited)) {
                return true;
            }
        }
        return false;
    }

    public Set<CompositeSemanticType> allSuperInterfaces() {
        Set<CompositeSemanticType> result = new LinkedHashSet<>();
        collectSuperInterfaces(this, result, Collections.newSetFromMap(new IdentityHashMap<>()));
        return Collections.unmodifiableSet(result);
    }

    private static void collectSuperInterfaces(
            CompositeSemanticType current,
            Set<CompositeSemanticType> result,
            Set<CompositeSemanticType> visited
    ) {
        if (!visited.add(current)) {
            return;
        }
        if (current.superClass != null) {
            collectSuperInterfaces(current.superClass, result, visited);
        }
        for (CompositeSemanticType iface : current.interfaces) {
            result.add(iface);
            collectSuperInterfaces(iface, result, visited);
        }
    }

    // ==================== SemanticType Implementation ====================

    @Override
    public String displayName() {
        return name;
    }

    @Override
    public boolean isNullable() {
        return isReferenceType();
    }

    public String llvmTypeName() {
        String prefix = switch (kind) {
            case STRUCT -> "%struct.";
            case UNION -> "%union.";
            case CLASS -> "%class.";
            case INTERFACE -> "%iface.";
            case ANNOTATION -> "%anno.";
            case ENUM -> "%enum.";
            case DUMMY -> "%dummy.";
        };
        return prefix + ownerModule.manglePrefix() + MangleCodec.encodeIdent(name);
    }

    public String enumDataLlvmTypeName() {
        return "%enum_data." + ownerModule.manglePrefix() + MangleCodec.encodeIdent(name);
    }

    // ==================== Fields, Constructors & Methods ====================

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

    public Optional<FieldSymbol> resolveFieldInHierarchy(String fieldName) {
        CompositeSemanticType cur = this;
        Set<CompositeSemanticType> visited = Collections.newSetFromMap(new IdentityHashMap<>());
        while (cur != null && visited.add(cur)) {
            FieldSymbol own = cur.fieldsByName.get(fieldName);
            if (own != null) {
                return Optional.of(own);
            }
            cur = cur.superClass;
        }
        for (CompositeSemanticType iface : allSuperInterfaces()) {
            FieldSymbol ifaceField = iface.fieldsByName.get(fieldName);
            if (ifaceField != null && ifaceField.isStatic()) {
                return Optional.of(ifaceField);
            }
        }
        return Optional.empty();
    }

    public boolean addProperty(PropertyInfo property) {
        return propertiesByName.putIfAbsent(property.name(), property) == null;
    }

    public Optional<PropertyInfo> resolveProperty(String propertyName) {
        return Optional.ofNullable(propertiesByName.get(propertyName));
    }

    public List<PropertyInfo> allDeclaredProperties() {
        return List.copyOf(propertiesByName.values());
    }

    /**
     * Resolves a property across this type, its superclass chain, and all superinterfaces.
     * When a subclass overrides only 'get' or only 'set', merges the inherited counterpart accessor
     * so callers still see the full effective property contract.
     */
    public Optional<PropertyInfo> resolvePropertyInHierarchy(String propertyName) {
        List<PropertyInfo> chain = new ArrayList<>();
        CompositeSemanticType cur = this;
        Set<CompositeSemanticType> visited = Collections.newSetFromMap(new IdentityHashMap<>());
        while (cur != null && visited.add(cur)) {
            PropertyInfo own = cur.propertiesByName.get(propertyName);
            if (own != null) {
                chain.add(own);
            }
            cur = cur.superClass;
        }
        for (CompositeSemanticType iface : allSuperInterfaces()) {
            PropertyInfo ifaceProp = iface.propertiesByName.get(propertyName);
            if (ifaceProp != null && !ifaceProp.modifiers().contains(TokenType.KW_PRIVATE)) {
                chain.add(ifaceProp);
            }
        }
        if (chain.isEmpty()) {
            return Optional.empty();
        }
        PropertyInfo primary = chain.getFirst();
        if (chain.size() == 1 || (primary.hasGetter() && primary.hasSetter())) {
            return Optional.of(primary);
        }
        FunctionSymbol mergedGetter = primary.getter().orElse(null);
        FunctionSymbol mergedSetter = primary.setter().orElse(null);
        for (int i = 1; i < chain.size(); i++) {
            PropertyInfo inherited = chain.get(i);
            if (inherited.isStatic() != primary.isStatic()) {
                continue;
            }
            if (mergedGetter == null && inherited.hasGetter()
                    && !inherited.getter().get().modifiers().contains(TokenType.KW_PRIVATE)) {
                mergedGetter = inherited.getter().get();
            }
            if (mergedSetter == null && inherited.hasSetter()
                    && !inherited.setter().get().modifiers().contains(TokenType.KW_PRIVATE)) {
                mergedSetter = inherited.setter().get();
            }
        }
        if (mergedGetter == primary.getter().orElse(null) && mergedSetter == primary.setter().orElse(null)) {
            return Optional.of(primary);
        }
        return Optional.of(new PropertyInfo(
                primary.name(),
                primary.type(),
                primary.modifiers(),
                primary.declarationPos(),
                primary.owner(),
                primary.isStatic(),
                mergedGetter,
                mergedSetter,
                primary.backingField().orElse(null),
                primary.isAutoGetOnly() && mergedSetter == null
        ));
    }

    public List<FieldSymbol> instanceFields() {
        return Collections.unmodifiableList(instanceFields);
    }

    /**
     * Returns all instance fields in layout order: ancestor class fields first, then own fields.
     */
    public List<FieldSymbol> allInstanceFields() {
        if ((!isClass() && !isDummy()) || superClass == null) {
            return instanceFields();
        }
        List<CompositeSemanticType> chain = new ArrayList<>();
        CompositeSemanticType cur = this;
        Set<CompositeSemanticType> visited = Collections.newSetFromMap(new IdentityHashMap<>());
        while (cur != null && visited.add(cur)) {
            chain.add(cur);
            cur = cur.superClass;
        }
        Collections.reverse(chain);
        List<FieldSymbol> all = new ArrayList<>();
        for (CompositeSemanticType cls : chain) {
            all.addAll(cls.instanceFields);
        }
        return Collections.unmodifiableList(all);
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
        Map<String, List<FunctionSymbol>> target = method.isUnsafeCall()
                ? (isStatic ? unsafeStaticMethods : unsafeInstanceMethods)
                : (isStatic ? staticMethods : instanceMethods);
        List<FunctionSymbol> overloads = target.computeIfAbsent(method.name(), _ -> new ArrayList<>());
        for (FunctionSymbol existing : overloads) {
            if (existing.hasSameParameterSignature(method)) {
                return false;
            }
        }
        overloads.add(method);
        return true;
    }

    public List<FunctionSymbol> resolveUnsafeInstanceMethods(String methodName) {
        List<FunctionSymbol> list = unsafeInstanceMethods.get(methodName);
        return list == null ? List.of() : List.copyOf(list);
    }

    public List<FunctionSymbol> resolveUnsafeStaticMethods(String methodName) {
        List<FunctionSymbol> list = unsafeStaticMethods.get(methodName);
        return list == null ? List.of() : List.copyOf(list);
    }

    public List<FunctionSymbol> allDeclaredUnsafeInstanceMethods() {
        List<FunctionSymbol> all = new ArrayList<>();
        for (List<FunctionSymbol> overloads : unsafeInstanceMethods.values()) {
            all.addAll(overloads);
        }
        return Collections.unmodifiableList(all);
    }

    public List<FunctionSymbol> allDeclaredUnsafeStaticMethods() {
        List<FunctionSymbol> all = new ArrayList<>();
        for (List<FunctionSymbol> overloads : unsafeStaticMethods.values()) {
            all.addAll(overloads);
        }
        return Collections.unmodifiableList(all);
    }

    public Optional<FunctionSymbol> findOwnUnsafeVariant(FunctionSymbol safeMethod, boolean isStatic) {
        List<FunctionSymbol> list = isStatic
                ? resolveUnsafeStaticMethods(safeMethod.name())
                : resolveUnsafeInstanceMethods(safeMethod.name());
        for (FunctionSymbol m : list) {
            if (m.hasSameParameterSignature(safeMethod)) {
                return Optional.of(m);
            }
        }
        return Optional.empty();
    }

    /**
     * Resolves a direct (non-virtual) {@code @UnsafeCall} counterpart of {@code safeMethod} in this type's hierarchy.
     * Stops at the first concrete safe declaration so a subclass that overrides only the safe method never inherits
     * a stale superclass {@code @UnsafeCall} variant.
     */
    public Optional<FunctionSymbol> findUnsafeVariantInHierarchy(FunctionSymbol safeMethod, boolean isStatic) {
        if (isStatic) {
            CompositeSemanticType cur = this;
            Set<CompositeSemanticType> visited = Collections.newSetFromMap(new IdentityHashMap<>());
            while (cur != null && visited.add(cur)) {
                Optional<FunctionSymbol> ownUnsafe = cur.findOwnUnsafeVariant(safeMethod, true);
                if (ownUnsafe.isPresent()) {
                    return ownUnsafe;
                }
                for (FunctionSymbol m : cur.resolveStaticMethods(safeMethod.name())) {
                    if (m.hasSameParameterSignature(safeMethod)) {
                        return Optional.empty();
                    }
                }
                cur = cur.superClass;
            }
            return Optional.empty();
        }

        if (isInterface()) {
            Optional<FunctionSymbol> ownUnsafe = findOwnUnsafeVariant(safeMethod, false);
            if (ownUnsafe.isPresent()) {
                return ownUnsafe;
            }
            for (InterfaceMethodCandidate cand : findMaximallySpecificInterfaceUnsafeMethods(safeMethod)) {
                return Optional.of(cand.method());
            }
            return Optional.empty();
        }

        CompositeSemanticType cur = this;
        Set<CompositeSemanticType> visited = Collections.newSetFromMap(new IdentityHashMap<>());
        while (cur != null && visited.add(cur)) {
            Optional<FunctionSymbol> ownUnsafe = cur.findOwnUnsafeVariant(safeMethod, false);
            if (ownUnsafe.isPresent()) {
                return ownUnsafe;
            }
            for (FunctionSymbol m : cur.resolveInstanceMethods(safeMethod.name())) {
                if (!m.modifiers().contains(TokenType.KW_PRIVATE)
                        && !m.modifiers().contains(TokenType.KW_ABSTRACT)
                        && m.hasSameParameterSignature(safeMethod)) {
                    return Optional.empty();
                }
            }
            cur = cur.superClass;
        }
        for (InterfaceMethodCandidate cand : findMaximallySpecificInterfaceUnsafeMethods(safeMethod)) {
            if (!cand.method().modifiers().contains(TokenType.KW_ABSTRACT)) {
                return Optional.of(cand.method());
            }
        }
        return Optional.empty();
    }

    public List<InterfaceMethodCandidate> findMaximallySpecificInterfaceUnsafeMethods(FunctionSymbol signature) {
        List<InterfaceMethodCandidate> declaring = new ArrayList<>();
        for (CompositeSemanticType iface : allSuperInterfaces()) {
            for (FunctionSymbol m : iface.resolveUnsafeInstanceMethods(signature.name())) {
                if (!m.modifiers().contains(TokenType.KW_PRIVATE) && m.hasSameParameterSignature(signature)) {
                    declaring.add(new InterfaceMethodCandidate(iface, m));
                }
            }
        }
        List<InterfaceMethodCandidate> maxSpecific = new ArrayList<>();
        for (InterfaceMethodCandidate cand : declaring) {
            boolean shadowed = false;
            for (InterfaceMethodCandidate other : declaring) {
                if (other.declaringInterface() != cand.declaringInterface()
                        && other.declaringInterface().isSubtypeOf(cand.declaringInterface())) {
                    shadowed = true;
                    break;
                }
            }
            if (!shadowed) {
                maxSpecific.add(cand);
            }
        }
        return Collections.unmodifiableList(maxSpecific);
    }

    public List<FunctionSymbol> resolveInstanceMethods(String methodName) {
        List<FunctionSymbol> list = instanceMethods.get(methodName);
        return list == null ? List.of() : List.copyOf(list);
    }

    public List<FunctionSymbol> allDeclaredInstanceMethods() {
        List<FunctionSymbol> all = new ArrayList<>();
        for (List<FunctionSymbol> overloads : instanceMethods.values()) {
            all.addAll(overloads);
        }
        return Collections.unmodifiableList(all);
    }

    public List<FunctionSymbol> resolveStaticMethods(String methodName) {
        List<FunctionSymbol> list = staticMethods.get(methodName);
        return list == null ? List.of() : List.copyOf(list);
    }

    public List<FunctionSymbol> allDeclaredStaticMethods() {
        List<FunctionSymbol> all = new ArrayList<>();
        for (List<FunctionSymbol> overloads : staticMethods.values()) {
            all.addAll(overloads);
        }
        return Collections.unmodifiableList(all);
    }

    /**
     * Resolves all instance methods with the given name across this type, its superclass chain,
     * and all superinterfaces, deduplicating overridden signatures in favor of the most specific type.
     */
    public record InterfaceMethodCandidate(CompositeSemanticType declaringInterface, FunctionSymbol method) {
    }

    public List<FunctionSymbol> resolveInstanceMethodsInHierarchy(String methodName) {
        List<FunctionSymbol> result = new ArrayList<>();

        CompositeSemanticType cur = this;
        Set<CompositeSemanticType> visited = Collections.newSetFromMap(new IdentityHashMap<>());
        while (cur != null && visited.add(cur)) {
            addNonOverridden(result, cur.resolveInstanceMethods(methodName));
            cur = cur.superClass;
        }

        List<FunctionSymbol> ifaceSignatures = new ArrayList<>();
        for (CompositeSemanticType iface : allSuperInterfaces()) {
            for (FunctionSymbol m : iface.resolveInstanceMethods(methodName)) {
                if (!m.modifiers().contains(TokenType.KW_PRIVATE)) {
                    addNonOverridden(ifaceSignatures, List.of(m));
                }
            }
        }
        for (FunctionSymbol sig : ifaceSignatures) {
            if (hasMatchingSignature(result, sig)) {
                continue;
            }
            List<InterfaceMethodCandidate> maxSpecific = findMaximallySpecificInterfaceMethods(sig);
            if (!maxSpecific.isEmpty()) {
                result.add(maxSpecific.getFirst().method());
            }
        }
        return Collections.unmodifiableList(result);
    }

    /**
     * Returns the maximally specific superinterfaces (excluding {@code this} itself) that directly declare
     * a non-private instance method matching {@code signature}'s name and parameter signature.
     */
    public List<InterfaceMethodCandidate> findMaximallySpecificInterfaceMethods(FunctionSymbol signature) {
        List<InterfaceMethodCandidate> declaring = new ArrayList<>();
        for (CompositeSemanticType iface : allSuperInterfaces()) {
            for (FunctionSymbol m : iface.resolveInstanceMethods(signature.name())) {
                if (!m.modifiers().contains(TokenType.KW_PRIVATE) && m.hasSameParameterSignature(signature)) {
                    declaring.add(new InterfaceMethodCandidate(iface, m));
                }
            }
        }
        List<InterfaceMethodCandidate> maxSpecific = new ArrayList<>();
        for (InterfaceMethodCandidate cand : declaring) {
            boolean shadowedBySubInterface = false;
            for (InterfaceMethodCandidate other : declaring) {
                if (other.declaringInterface() != cand.declaringInterface()
                        && other.declaringInterface().isSubtypeOf(cand.declaringInterface())) {
                    shadowedBySubInterface = true;
                    break;
                }
            }
            if (!shadowedBySubInterface) {
                maxSpecific.add(cand);
            }
        }
        return Collections.unmodifiableList(maxSpecific);
    }

    /**
     * Returns true if this type (when non-interface) or any class in its superclass chain declares
     * a concrete (non-abstract, non-private) instance method matching {@code signature}.
     */
    public boolean hasConcreteClassOrValueMethod(FunctionSymbol signature) {
        CompositeSemanticType cur = this;
        Set<CompositeSemanticType> visited = Collections.newSetFromMap(new IdentityHashMap<>());
        while (cur != null && visited.add(cur)) {
            if (!cur.isInterface()) {
                for (FunctionSymbol m : cur.resolveInstanceMethods(signature.name())) {
                    if (!m.modifiers().contains(TokenType.KW_PRIVATE)
                            && !m.modifiers().contains(TokenType.KW_ABSTRACT)
                            && m.hasSameParameterSignature(signature)) {
                        return true;
                    }
                }
            }
            cur = cur.superClass;
        }
        return false;
    }

    /**
     * Returns true if this type itself directly declares a non-private instance method matching {@code signature}.
     */
    public boolean declaresOwnNonPrivateInstanceMethod(FunctionSymbol signature) {
        for (FunctionSymbol m : resolveInstanceMethods(signature.name())) {
            if (!m.modifiers().contains(TokenType.KW_PRIVATE) && m.hasSameParameterSignature(signature)) {
                return true;
            }
        }
        return false;
    }

    private static boolean hasMatchingSignature(List<FunctionSymbol> list, FunctionSymbol target) {
        for (FunctionSymbol existing : list) {
            if (existing.hasSameParameterSignature(target)) {
                return true;
            }
        }
        return false;
    }

    public List<FunctionSymbol> resolveStaticMethodsInHierarchy(String methodName) {
        List<FunctionSymbol> result = new ArrayList<>();
        CompositeSemanticType cur = this;
        Set<CompositeSemanticType> visited = Collections.newSetFromMap(new IdentityHashMap<>());
        while (cur != null && visited.add(cur)) {
            addNonOverridden(result, cur.resolveStaticMethods(methodName));
            cur = cur.superClass;
        }
        return Collections.unmodifiableList(result);
    }

    /**
     * Finds the first matching method signature in any ancestor class or superinterface (excluding this type itself).
     */
    public Optional<FunctionSymbol> findInheritedInstanceMethod(FunctionSymbol candidate) {
        CompositeSemanticType cur = this.superClass;
        Set<CompositeSemanticType> visited = Collections.newSetFromMap(new IdentityHashMap<>());
        while (cur != null && visited.add(cur)) {
            for (FunctionSymbol m : cur.resolveInstanceMethods(candidate.name())) {
                if (m.hasSameParameterSignature(candidate)) {
                    return Optional.of(m);
                }
            }
            cur = cur.superClass;
        }
        for (CompositeSemanticType iface : allSuperInterfaces()) {
            for (FunctionSymbol m : iface.resolveInstanceMethods(candidate.name())) {
                if (m.hasSameParameterSignature(candidate)) {
                    return Optional.of(m);
                }
            }
        }
        return Optional.empty();
    }

    /**
     * Collects all inherited matching signatures across superclass and superinterfaces (excluding this type itself).
     */
    public List<FunctionSymbol> findAllInheritedInstanceMethods(FunctionSymbol candidate) {
        List<FunctionSymbol> matches = new ArrayList<>();
        CompositeSemanticType cur = this.superClass;
        Set<CompositeSemanticType> visited = Collections.newSetFromMap(new IdentityHashMap<>());
        while (cur != null && visited.add(cur)) {
            for (FunctionSymbol m : cur.resolveInstanceMethods(candidate.name())) {
                if (m.hasSameParameterSignature(candidate)) {
                    matches.add(m);
                }
            }
            cur = cur.superClass;
        }
        for (CompositeSemanticType iface : allSuperInterfaces()) {
            for (FunctionSymbol m : iface.resolveInstanceMethods(candidate.name())) {
                if (m.hasSameParameterSignature(candidate)) {
                    matches.add(m);
                }
            }
        }
        return matches;
    }

    private static void addNonOverridden(List<FunctionSymbol> dest, List<FunctionSymbol> incoming) {
        for (FunctionSymbol cand : incoming) {
            boolean alreadyCovered = false;
            for (FunctionSymbol existing : dest) {
                if (existing.hasSameParameterSignature(cand)) {
                    alreadyCovered = true;
                    break;
                }
            }
            if (!alreadyCovered) {
                dest.add(cand);
            }
        }
    }

    public Optional<FunctionSymbol> findExactInstanceMethod(String methodName, List<SemanticType> paramTypes) {
        for (FunctionSymbol fn : resolveInstanceMethodsInHierarchy(methodName)) {
            if (!fn.isVariadic() && fn.signature().parameterTypes().equals(paramTypes)) {
                return Optional.of(fn);
            }
        }
        return Optional.empty();
    }



    // ==================== @Expose Metadata ====================

    public void markExposedField(FieldSymbol field) {
        exposedFields.add(field);
    }

    public boolean isExposedField(FieldSymbol field) {
        return exposedFields.contains(field);
    }

    public void markExposedProperty(PropertyInfo property) {
        exposedProperties.add(property);
    }

    public boolean isExposedProperty(PropertyInfo property) {
        return exposedProperties.contains(property);
    }

    public void markExposedMethod(FunctionSymbol method) {
        exposedMethods.add(method);
    }

    public boolean isExposedMethod(FunctionSymbol method) {
        return exposedMethods.contains(method);
    }

    public Set<FieldSymbol> exposedFields() {
        return Collections.unmodifiableSet(exposedFields);
    }

    public Set<PropertyInfo> exposedProperties() {
        return Collections.unmodifiableSet(exposedProperties);
    }

    public Set<FunctionSymbol> exposedMethods() {
        return Collections.unmodifiableSet(exposedMethods);
    }

    // ==================== Record Synthesized Metadata ====================

    public void setRecordComponentAccessorModifiers(FieldSymbol field, Set<TokenType> accessorMods) {
        recordComponentAccessorModifiers.put(
                field,
                Collections.unmodifiableSet(
                        accessorMods.isEmpty() ? EnumSet.noneOf(TokenType.class) : EnumSet.copyOf(accessorMods)
                )
        );
    }

    public Set<TokenType> recordComponentAccessorModifiers(FieldSymbol field) {
        return recordComponentAccessorModifiers.getOrDefault(field, Set.of(TokenType.KW_PUBLIC));
    }

    public void setSynthesizedCanonicalConstructor(FunctionSymbol ctor) {
        this.synthesizedCanonicalConstructor = ctor;
    }

    public Optional<FunctionSymbol> synthesizedCanonicalConstructor() {
        return Optional.ofNullable(synthesizedCanonicalConstructor);
    }

    public void registerSynthesizedAccessor(FunctionSymbol accessor, FieldSymbol field) {
        synthesizedAccessors.put(accessor, field);
    }

    public Map<FunctionSymbol, FieldSymbol> synthesizedAccessors() {
        return Collections.unmodifiableMap(synthesizedAccessors);
    }

    public void setSynthesizedEquals(FunctionSymbol equalsMethod) {
        this.synthesizedEquals = equalsMethod;
    }

    public Optional<FunctionSymbol> synthesizedEquals() {
        return Optional.ofNullable(synthesizedEquals);
    }

    public void setSynthesizedHashCode(FunctionSymbol hashCodeMethod) {
        this.synthesizedHashCode = hashCodeMethod;
    }

    public Optional<FunctionSymbol> synthesizedHashCode() {
        return Optional.ofNullable(synthesizedHashCode);
    }

    public void setSynthesizedToString(FunctionSymbol toStringMethod) {
        this.synthesizedToString = toStringMethod;
    }

    public Optional<FunctionSymbol> synthesizedToString() {
        return Optional.ofNullable(synthesizedToString);
    }


    // ==================== Enum Metadata ====================

    public PrimitiveType enumBackingType() {
        return enumBackingType;
    }

    public void setEnumBackingType(PrimitiveType backingType) {
        this.enumBackingType = Objects.requireNonNull(backingType, "backingType cannot be null");
    }

    public boolean addEnumVariant(EnumVariantInfo variant) {
        if (enumVariantsByName.putIfAbsent(variant.name(), variant) != null) {
            return false;
        }
        enumVariants.add(variant);
        if (!variant.value().equals(BigInteger.valueOf(variant.ordinal()))) {
            enumValuesSequential = false;
        }
        return true;
    }

    public List<EnumVariantInfo> enumVariants() {
        return Collections.unmodifiableList(enumVariants);
    }

    public Optional<EnumVariantInfo> resolveEnumVariant(String variantName) {
        return Optional.ofNullable(enumVariantsByName.get(variantName));
    }

    public boolean areEnumValuesSequential() {
        return enumValuesSequential;
    }

    public boolean hasVariantOverrideFor(FunctionSymbol method) {
        for (EnumVariantInfo variant : enumVariants) {
            if (variant.findMethodOverride(method).isPresent()) {
                return true;
            }
        }
        return false;
    }

    public void setSynthesizedEnumBuiltIns(
            FunctionSymbol nameFn,
            FunctionSymbol ordinalFn,
            FunctionSymbol valueFn,
            FunctionSymbol compareToFn,
            FunctionSymbol equalsFn,
            FunctionSymbol hashCodeFn,
            FunctionSymbol toStringFn,
            FunctionSymbol valuesFn,
            FunctionSymbol valueOfFn
    ) {
        this.synthesizedEnumName = nameFn;
        this.synthesizedEnumOrdinal = ordinalFn;
        this.synthesizedEnumValue = valueFn;
        this.synthesizedEnumCompareTo = compareToFn;
        this.synthesizedEquals = equalsFn;
        this.synthesizedHashCode = hashCodeFn;
        this.synthesizedToString = toStringFn;
        this.synthesizedEnumValues = valuesFn;
        this.synthesizedEnumValueOf = valueOfFn;
    }

    public Optional<FunctionSymbol> synthesizedEnumName() { return Optional.ofNullable(synthesizedEnumName); }
    public Optional<FunctionSymbol> synthesizedEnumOrdinal() { return Optional.ofNullable(synthesizedEnumOrdinal); }
    public Optional<FunctionSymbol> synthesizedEnumValue() { return Optional.ofNullable(synthesizedEnumValue); }
    public Optional<FunctionSymbol> synthesizedEnumCompareTo() { return Optional.ofNullable(synthesizedEnumCompareTo); }
    public Optional<FunctionSymbol> synthesizedEnumValues() { return Optional.ofNullable(synthesizedEnumValues); }
    public Optional<FunctionSymbol> synthesizedEnumValueOf() { return Optional.ofNullable(synthesizedEnumValueOf); }

    // ==================== Generics Metadata & Generic Methods ====================

    public void setGenericOrigin(GenericTypeTemplate template, List<SemanticType> typeArguments) {
        this.genericTemplate = Objects.requireNonNull(template, "template cannot be null");
        this.genericTypeArguments = List.copyOf(typeArguments);
    }

    public Optional<GenericTypeTemplate> genericTemplate() {
        return Optional.ofNullable(genericTemplate);
    }

    public List<SemanticType> genericTypeArguments() {
        return genericTypeArguments;
    }

    public boolean isGenericSpecialization() {
        return genericTemplate != null;
    }

    public void addGenericMethod(GenericFunctionTemplate template) {
        Map<String, List<GenericFunctionTemplate>> target = template.isStatic()
                ? genericStaticMethods
                : genericInstanceMethods;
        target.computeIfAbsent(template.name(), _ -> new ArrayList<>()).add(template);
    }

    public List<GenericFunctionTemplate> resolveGenericInstanceMethods(String methodName) {
        List<GenericFunctionTemplate> list = genericInstanceMethods.get(methodName);
        return list == null ? List.of() : List.copyOf(list);
    }

    public List<GenericFunctionTemplate> resolveGenericStaticMethods(String methodName) {
        List<GenericFunctionTemplate> list = genericStaticMethods.get(methodName);
        return list == null ? List.of() : List.copyOf(list);
    }

    public List<GenericFunctionTemplate> resolveGenericInstanceMethodsInHierarchy(String methodName) {
        List<GenericFunctionTemplate> result = new ArrayList<>();
        Set<CompositeSemanticType> visited = Collections.newSetFromMap(new IdentityHashMap<>());
        CompositeSemanticType cur = this;
        while (cur != null && visited.add(cur)) {
            List<GenericFunctionTemplate> own = cur.genericInstanceMethods.get(methodName);
            if (own != null) {
                result.addAll(own);
            }
            cur = cur.superClass;
        }
        for (CompositeSemanticType iface : allSuperInterfaces()) {
            List<GenericFunctionTemplate> ifaceOwn = iface.genericInstanceMethods.get(methodName);
            if (ifaceOwn != null) {
                for (GenericFunctionTemplate tpl : ifaceOwn) {
                    if (!tpl.modifiers().contains(TokenType.KW_PRIVATE)) {
                        result.add(tpl);
                    }
                }
            }
        }
        return result;
    }

    public List<GenericFunctionTemplate> resolveGenericStaticMethodsInHierarchy(String methodName) {
        List<GenericFunctionTemplate> result = new ArrayList<>();
        Set<CompositeSemanticType> visited = Collections.newSetFromMap(new IdentityHashMap<>());
        CompositeSemanticType cur = this;
        while (cur != null && visited.add(cur)) {
            List<GenericFunctionTemplate> own = cur.genericStaticMethods.get(methodName);
            if (own != null) {
                result.addAll(own);
            }
            cur = cur.superClass;
        }
        return result;
    }

    // ==================== Layout ====================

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

    /**
     * For structs/unions: value size in bytes.
     * For classes: heap object size in bytes (vtable pointer + inherited fields + own fields).
     */
    public long sizeBytes() {
        return sizeBytes;
    }

    public long alignBytes() {
        return alignBytes;
    }

    public boolean isCApiCompatible() {
        if (!isValueType() || layoutInvalid) {
            return false;
        }
        if (isEnum()) {
            return true;
        }
        for (FieldSymbol field : instanceFields) {
            if (!TypeCompatibility.isCApiCompatible(field.type(), false, false)) {
                return false;
            }
        }
        return true;
    }

    @Override
    public boolean equals(Object o) {
        if (this == o) {
            return true;
        }
        if (this.genericTemplate != null && o instanceof CompositeSemanticType other && other.genericTemplate != null) {
            return this.genericTemplate == other.genericTemplate
                    && this.genericTypeArguments.equals(other.genericTypeArguments);
        }
        return false;
    }

    @Override
    public int hashCode() {
        if (genericTemplate != null) {
            return Objects.hash(System.identityHashCode(genericTemplate), genericTypeArguments);
        }
        return System.identityHashCode(this);
    }

    @Override
    public String toString() {
        String kw = switch (kind) {
            case STRUCT -> "struct ";
            case UNION -> "union ";
            case CLASS -> "class ";
            case INTERFACE -> "interface ";
            case ANNOTATION -> "annotation ";
            case ENUM -> "enum ";
            case DUMMY -> "dummy ";
        };
        return kw + name;
    }
}