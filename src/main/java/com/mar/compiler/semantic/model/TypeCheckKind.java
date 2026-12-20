package com.mar.compiler.semantic.model;

public enum TypeCheckKind {
    ALWAYS_TRUE,
    ALWAYS_FALSE,
    NON_NULL_ONLY,
    CLASS_CHECK,
    OBJ_TO_IFACE_CHECK,
    IFACE_TO_CLASS_OR_VALUE_CHECK,
    IFACE_TO_IFACE_CHECK
}