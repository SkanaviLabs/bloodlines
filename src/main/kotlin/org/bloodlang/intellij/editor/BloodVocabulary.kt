// Copyright 2026 Stanislav Yurin, AI Security Engineering LLC d/b/a Skanavi
// SPDX-License-Identifier: Apache-2.0

package org.bloodlang.intellij.editor

/** Words completion can offer, grouped by the grammar position in which the compiler accepts them. */
internal object BloodVocabulary {

    val ITEM_WORDS = listOf(
        "fn", "struct", "enum", "const", "type", "trait", "service", "layer", "bundle", "linear", "extern", "shareable",
    )
    val TOP_LEVEL_WORDS = listOf("namespace", "pub", "priv", "impl", "test", "prop") + ITEM_WORDS
    val LINEAR_WORDS = listOf("struct", "enum")
    val VISIBILITY_WORDS = listOf("pub", "priv")
    val BINDING_WORDS = listOf("mut", "move")
    val OPERATION_WORDS = listOf("fn")
    val LAYER_STEP_WORDS = listOf("let", "defer", "errdefer")
    val SIGNATURE_WORDS = listOf("needs", "fails", "requires", "ensures")

    val TYPE_WORDS = listOf("view", "dyn", "buf", "simd")

    val EXPRESSION_WORDS = listOf(
        "if", "match", "for", "while", "loop", "true", "false", "move", "try", "provide", "scope", "fork", "all",
        "race", "race_ok", "with_timeout", "quote", "return", "fail",
    )
    val STATEMENT_WORDS = listOf("let", "assert", "defer", "errdefer")
    val LOOP_WORDS = listOf("break", "continue")
    val INFIX_WORDS = listOf("is", "catch")

    /** Keywords after which nothing, or a delimiter, may follow directly. */
    val STANDALONE_WORDS = setOf("true", "false", "self", "Self", "break", "continue", "return")

    val SCALAR_TYPES = listOf(
        "bool", "str", "u8", "u16", "u32", "u64", "i8", "i16", "i32", "i64", "f16", "f32", "f64",
    )

    /** `@prelude` items of `std`, which resolve without a qualifier. */
    val PRELUDE_TYPES = listOf(
        "Vec", "Option", "Result", "Map", "Set", "Box", "Ordering", "Shared", "Mutex", "Atomic", "NotFound", "Malformed",
    )
    private val PRELUDE_TRAITS = listOf(
        "Eq", "Ord", "Hash", "Show", "Default", "Copy", "Clone", "Discard", "Storable", "Portable", "Shareable",
    )
    val BUILTIN_TYPES = SCALAR_TYPES + PRELUDE_TYPES + PRELUDE_TRAITS

    val BUILTIN_CONSTRUCTORS = listOf("new", "with_capacity", "default", "of_str", "from_vec", "from_utf8")

    /** Names worth asking the semantic model about; unknown ones are dropped by it. */
    val BUILTIN_MEMBERS: List<String> = listOf(
        "abs", "and_then", "byte", "cap", "chars", "clamp", "clear", "clone", "cloned", "cmp", "contains", "count", "ends_with",
        "eq", "err", "error", "filter", "find", "find_from", "first", "floor_char_boundary", "get", "get_cloned",
        "get_view", "insert", "into_inner", "is_char_boundary", "is_empty", "is_err", "is_none", "is_ok", "is_some", "items",
        "items_view", "join", "keys_view", "last", "len", "lines", "load", "lookup", "map", "max", "min", "next", "ok",
        "ok_or", "or", "pop", "push", "push_byte", "push_bytes", "push_str", "remove", "replace", "retain", "set",
        "shift_remove", "slice", "slice_mut", "sort", "sort_by", "sorted_by_key", "split", "starts_with", "store", "take", "to_owned",
        "to_str", "to_vec", "trim", "try_unwrap", "unwrap_or", "value", "view", "view_of", "view_span",
    ) + SCALAR_TYPES.filter { it != "bool" && it != "str" }.map { "to_$it" }
}
