package com.mar.compiler.semantic.model;

public enum MemberKind {
    SLICE_PTR,
    SLICE_LENGTH,
    STRING_LENGTH,
    STRING_C_STRING,
    STRING_IS_NULL_TERMINATED,
    STRING_TO_C_READY,
    BUILTIN_EQUALS,
    BUILTIN_HASH_CODE,
    BUILTIN_TO_STRING
}