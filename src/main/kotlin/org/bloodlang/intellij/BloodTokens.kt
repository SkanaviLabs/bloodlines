package org.bloodlang.intellij

import com.intellij.psi.tree.IElementType
import com.intellij.psi.tree.IFileElementType
import com.intellij.psi.tree.TokenSet

/**
 * Element type for lexical tokens of the Blood language.
 */
class BloodTokenType(debugName: String) : IElementType(debugName, BloodLanguage)

/**
 * Element type for composite PSI nodes of the Blood language.
 */
class BloodElementType(debugName: String) : IElementType(debugName, BloodLanguage)

/**
 * All token and composite element types, keyword tables and token sets used by
 * the lexer, parser, highlighter and find-usages support.
 */
object BloodTypes {

    // ---------------------------------------------------------------------
    // Lexical tokens
    // ---------------------------------------------------------------------

    @JvmField val WHITE_SPACE = BloodTokenType("WHITE_SPACE")
    @JvmField val LINE_COMMENT = BloodTokenType("LINE_COMMENT")
    @JvmField val DOC_COMMENT = BloodTokenType("DOC_COMMENT")
    @JvmField val SHEBANG = BloodTokenType("SHEBANG")

    /** A hard reserved keyword. The spelling is [IElementType] shared, compare token text. */
    @JvmField val KEYWORD = BloodTokenType("KEYWORD")
    @JvmField val IDENTIFIER = BloodTokenType("IDENTIFIER")

    @JvmField val INTEGER = BloodTokenType("INTEGER")
    @JvmField val FLOAT = BloodTokenType("FLOAT")
    @JvmField val CHAR = BloodTokenType("CHAR")

    /**
     * Legacy opaque ordinary-string token. [BloodLexer] no longer emits it:
     * ordinary strings are `STRING_START`, `STRING_TEXT`, `STRING_ESCAPE`,
     * `STRING_INTERP_START` / `STRING_NAME_START` / `STRING_INTERP_END` and
     * `STRING_END` pieces. Kept as a compatibility token type for unchanged
     * parser/highlighter code during incremental migration.
     */
    @Deprecated("BloodLexer now emits STRING_START/STRING_TEXT/STRING_ESCAPE/STRING_END and interpolation tokens")
    @JvmField val STRING = BloodTokenType("STRING")

    /** Raw string `r"..."` or `r#"..."#` (verbatim, no escapes or interpolation; may span lines). */
    @JvmField val RAW_STRING = BloodTokenType("RAW_STRING")

    /**
     * Legacy opaque block-string token. [BloodLexer] no longer emits it:
     * block strings use the same `STRING_START`/`STRING_TEXT`/.../`STRING_END`
     * pieces as ordinary strings. Kept as a compatibility token type.
     */
    @Deprecated("BloodLexer now emits STRING_START/STRING_TEXT/STRING_ESCAPE/STRING_END and interpolation tokens")
    @JvmField val BLOCK_STRING = BloodTokenType("BLOCK_STRING")

    /** Opening delimiter: `"` for an ordinary string, `"""` for a block string. */
    @JvmField val STRING_START = BloodTokenType("STRING_START")

    /** Literal string text with no active escape or interpolation marker; may contain newlines. */
    @JvmField val STRING_TEXT = BloodTokenType("STRING_TEXT")

    /** One escape sequence (`\n`, `\"`, `\xNN`, `\u{...}`) or the literal-dollar escape `$$`. */
    @JvmField val STRING_ESCAPE = BloodTokenType("STRING_ESCAPE")

    /** Closing delimiter: `"` for ordinary strings, indentation + `"""` for block strings. */
    @JvmField val STRING_END = BloodTokenType("STRING_END")

    /** `${` opening a braced interpolation expression hole inside an ordinary/block string. */
    @JvmField val STRING_INTERP_START = BloodTokenType("STRING_INTERP_START")

    /** `$` of a `$name` short interpolation hole; the following token is the IDENTIFIER leaf. */
    @JvmField val STRING_NAME_START = BloodTokenType("STRING_NAME_START")

    /** `}` closing the innermost `${...}` interpolation hole. */
    @JvmField val STRING_INTERP_END = BloodTokenType("STRING_INTERP_END")

    /** Byte string `b"..."` (no interpolation). */
    @JvmField val BYTE_STRING = BloodTokenType("BYTE_STRING")

    /** C string `c"..."` (no interpolation). */
    @JvmField val C_STRING = BloodTokenType("C_STRING")

    /** Hash pin `@#<hex digits>`: references a definition at an exact content hash. */
    @JvmField val PIN = BloodTokenType("PIN")

    /** `$`: quote splice / typed-hole marker outside strings (a single character; inside strings use the STRING_* tokens). */
    @JvmField val DOLLAR = BloodTokenType("DOLLAR")

    @JvmField val LPAREN = BloodTokenType("LPAREN")
    @JvmField val RPAREN = BloodTokenType("RPAREN")
    @JvmField val LBRACE = BloodTokenType("LBRACE")
    @JvmField val RBRACE = BloodTokenType("RBRACE")
    @JvmField val LBRACKET = BloodTokenType("LBRACKET")
    @JvmField val RBRACKET = BloodTokenType("RBRACKET")
    @JvmField val DOT = BloodTokenType("DOT")
    @JvmField val DOTDOT = BloodTokenType("DOTDOT")

    /** `..=`: accepted by the installed v0.0.19 language material; kept as an editor token. */
    @JvmField val DOTDOT_EQ = BloodTokenType("DOTDOT_EQ")
    @JvmField val ELLIPSIS = BloodTokenType("ELLIPSIS")
    @JvmField val COMMA = BloodTokenType("COMMA")
    @JvmField val COLON = BloodTokenType("COLON")
    @JvmField val SEMICOLON = BloodTokenType("SEMICOLON")
    @JvmField val AT = BloodTokenType("AT")
    @JvmField val QUESTION = BloodTokenType("QUESTION")
    @JvmField val QQ = BloodTokenType("QQ")

    @JvmField val ARROW = BloodTokenType("ARROW")
    @JvmField val FAT_ARROW = BloodTokenType("FAT_ARROW")
    @JvmField val EQ = BloodTokenType("EQ")
    @JvmField val EQEQ = BloodTokenType("EQEQ")
    @JvmField val NEQ = BloodTokenType("NEQ")
    @JvmField val LT = BloodTokenType("LT")
    @JvmField val LE = BloodTokenType("LE")
    @JvmField val GT = BloodTokenType("GT")
    @JvmField val GE = BloodTokenType("GE")

    @JvmField val PLUS = BloodTokenType("PLUS")
    @JvmField val MINUS = BloodTokenType("MINUS")
    @JvmField val STAR = BloodTokenType("STAR")
    @JvmField val SLASH = BloodTokenType("SLASH")
    @JvmField val PERCENT = BloodTokenType("PERCENT")
    @JvmField val AMP = BloodTokenType("AMP")
    @JvmField val AMPAMP = BloodTokenType("AMPAMP")
    @JvmField val PIPE = BloodTokenType("PIPE")
    @JvmField val PIPE_PIPE = BloodTokenType("PIPE_PIPE")
    @JvmField val CARET = BloodTokenType("CARET")
    @JvmField val TILDE = BloodTokenType("TILDE")
    @JvmField val BANG = BloodTokenType("BANG")
    @JvmField val SHL = BloodTokenType("SHL")
    @JvmField val SHR = BloodTokenType("SHR")

    // Compound-assignment spellings are deliberately grouped as editor-level
    // tokens for highlighting (like DOTDOT_EQ above); they are not a claim
    // about exact compiler token boundaries.
    @JvmField val PLUS_EQ = BloodTokenType("PLUS_EQ")
    @JvmField val MINUS_EQ = BloodTokenType("MINUS_EQ")
    @JvmField val STAR_EQ = BloodTokenType("STAR_EQ")
    @JvmField val SLASH_EQ = BloodTokenType("SLASH_EQ")
    @JvmField val PERCENT_EQ = BloodTokenType("PERCENT_EQ")
    @JvmField val AMP_EQ = BloodTokenType("AMP_EQ")
    @JvmField val PIPE_EQ = BloodTokenType("PIPE_EQ")
    @JvmField val CARET_EQ = BloodTokenType("CARET_EQ")
    @JvmField val SHL_EQ = BloodTokenType("SHL_EQ")
    @JvmField val SHR_EQ = BloodTokenType("SHR_EQ")

    @JvmField val BAD_CHARACTER = BloodTokenType("BAD_CHARACTER")

    // ---------------------------------------------------------------------
    // Composite PSI nodes
    // ---------------------------------------------------------------------

    @JvmField val FILE = IFileElementType("BLOOD_FILE", BloodLanguage)

    @JvmField val NAMESPACE_DECL = BloodElementType("NAMESPACE_DECL")
    @JvmField val ATTRIBUTE = BloodElementType("ATTRIBUTE")

    /** Wraps a contextual keyword that the parser recognised in this position. */
    @JvmField val CONTEXTUAL_KEYWORD = BloodElementType("CONTEXTUAL_KEYWORD")

    /** The declared name leaf inside a named element. */
    @JvmField val NAME = BloodElementType("NAME")

    /** One interpolated ordinary/block string literal (`STRING_START` ... `STRING_END`). */
    @JvmField val STRING_LITERAL = BloodElementType("STRING_LITERAL")

    /** One interpolation hole: `$` + name reference, or `${` + expression + `}`. */
    @JvmField val STRING_HOLE = BloodElementType("STRING_HOLE")

    /** An identifier usage; owns a [org.bloodlang.intellij.resolve.BloodReference]. */
    @JvmField val REFERENCE_EXPR = BloodElementType("REFERENCE_EXPR")

    /** A pattern in an expression where its binders have no branch/body scope. */
    @JvmField val PATTERN = BloodElementType("PATTERN")

    @JvmField val FN_DECL = BloodElementType("FN_DECL")
    @JvmField val OP_DECL = BloodElementType("OP_DECL")
    @JvmField val STRUCT_DECL = BloodElementType("STRUCT_DECL")
    @JvmField val ENUM_DECL = BloodElementType("ENUM_DECL")
    @JvmField val CONST_DECL = BloodElementType("CONST_DECL")
    @JvmField val TYPE_ALIAS_DECL = BloodElementType("TYPE_ALIAS_DECL")
    @JvmField val TRAIT_DECL = BloodElementType("TRAIT_DECL")
    @JvmField val SERVICE_DECL = BloodElementType("SERVICE_DECL")
    @JvmField val LAYER_DECL = BloodElementType("LAYER_DECL")
    @JvmField val BUNDLE_DECL = BloodElementType("BUNDLE_DECL")
    @JvmField val IMPL_DECL = BloodElementType("IMPL_DECL")
    @JvmField val TEST_DECL = BloodElementType("TEST_DECL")

    @JvmField val TYPE_PARAM_LIST = BloodElementType("TYPE_PARAM_LIST")
    @JvmField val TYPE_PARAM = BloodElementType("TYPE_PARAM")
    @JvmField val PARAM_LIST = BloodElementType("PARAM_LIST")
    @JvmField val PARAM = BloodElementType("PARAM")
    @JvmField val FIELD_LIST = BloodElementType("FIELD_LIST")
    @JvmField val FIELD_DECL = BloodElementType("FIELD_DECL")
    @JvmField val VARIANT_LIST = BloodElementType("VARIANT_LIST")
    @JvmField val VARIANT_DECL = BloodElementType("VARIANT_DECL")
    @JvmField val BINDER = BloodElementType("BINDER")

    @JvmField val BLOCK = BloodElementType("BLOCK")
    @JvmField val LET_DECL = BloodElementType("LET_DECL")
    @JvmField val FOR_EXPR = BloodElementType("FOR_EXPR")
    @JvmField val LOOP_EXPR = BloodElementType("LOOP_EXPR")
    @JvmField val IF_EXPR = BloodElementType("IF_EXPR")
    @JvmField val WHILE_EXPR = BloodElementType("WHILE_EXPR")
    @JvmField val MATCH_EXPR = BloodElementType("MATCH_EXPR")
    @JvmField val MATCH_ARM = BloodElementType("MATCH_ARM")
    @JvmField val CATCH_EXPR = BloodElementType("CATCH_EXPR")
    @JvmField val CATCH_ARM = BloodElementType("CATCH_ARM")
    @JvmField val CLOSURE = BloodElementType("CLOSURE")
    @JvmField val STRUCT_LITERAL = BloodElementType("STRUCT_LITERAL")

    // ---------------------------------------------------------------------
    // Expression AST nodes
    // ---------------------------------------------------------------------

    @JvmField val LITERAL_EXPR = BloodElementType("LITERAL_EXPR")
    @JvmField val PATH_EXPR = BloodElementType("PATH_EXPR")
    @JvmField val PAREN_EXPR = BloodElementType("PAREN_EXPR")
    @JvmField val TUPLE_EXPR = BloodElementType("TUPLE_EXPR")
    @JvmField val LIST_EXPR = BloodElementType("LIST_EXPR")
    @JvmField val COMPREHENSION_EXPR = BloodElementType("COMPREHENSION_EXPR")
    @JvmField val UNARY_EXPR = BloodElementType("UNARY_EXPR")
    @JvmField val BINARY_EXPR = BloodElementType("BINARY_EXPR")
    @JvmField val ASSIGN_EXPR = BloodElementType("ASSIGN_EXPR")
    @JvmField val RANGE_EXPR = BloodElementType("RANGE_EXPR")
    @JvmField val IS_EXPR = BloodElementType("IS_EXPR")
    @JvmField val FIELD_EXPR = BloodElementType("FIELD_EXPR")
    @JvmField val INDEX_EXPR = BloodElementType("INDEX_EXPR")
    @JvmField val CALL_EXPR = BloodElementType("CALL_EXPR")
    @JvmField val TYPE_APPLICATION_EXPR = BloodElementType("TYPE_APPLICATION_EXPR")
    @JvmField val ARGUMENT_LIST = BloodElementType("ARGUMENT_LIST")
    @JvmField val ARGUMENT = BloodElementType("ARGUMENT")
    @JvmField val NAMED_ARGUMENT = BloodElementType("NAMED_ARGUMENT")
    @JvmField val TYPE_ARGUMENT_LIST = BloodElementType("TYPE_ARGUMENT_LIST")
    @JvmField val PROPAGATE_EXPR = BloodElementType("PROPAGATE_EXPR")
    @JvmField val CONSTRUCT_EXPR = BloodElementType("CONSTRUCT_EXPR")
    @JvmField val SPREAD_FIELD = BloodElementType("SPREAD_FIELD")
    @JvmField val TAGGED_STRING_EXPR = BloodElementType("TAGGED_STRING_EXPR")

    @JvmField val TRY_EXPR = BloodElementType("TRY_EXPR")
    @JvmField val ASSERT_EXPR = BloodElementType("ASSERT_EXPR")
    @JvmField val FAIL_EXPR = BloodElementType("FAIL_EXPR")
    @JvmField val RETURN_EXPR = BloodElementType("RETURN_EXPR")
    @JvmField val BREAK_EXPR = BloodElementType("BREAK_EXPR")
    @JvmField val CONTINUE_EXPR = BloodElementType("CONTINUE_EXPR")
    @JvmField val DEFER_EXPR = BloodElementType("DEFER_EXPR")
    @JvmField val ERRDEFER_EXPR = BloodElementType("ERRDEFER_EXPR")
    @JvmField val PROVIDE_EXPR = BloodElementType("PROVIDE_EXPR")
    @JvmField val SCOPE_EXPR = BloodElementType("SCOPE_EXPR")
    @JvmField val FORK_EXPR = BloodElementType("FORK_EXPR")
    @JvmField val ALL_EXPR = BloodElementType("ALL_EXPR")
    @JvmField val RACE_EXPR = BloodElementType("RACE_EXPR")
    @JvmField val RACE_OK_EXPR = BloodElementType("RACE_OK_EXPR")
    @JvmField val WITH_TIMEOUT_EXPR = BloodElementType("WITH_TIMEOUT_EXPR")
    @JvmField val QUOTE_EXPR = BloodElementType("QUOTE_EXPR")
    @JvmField val HOLE_EXPR = BloodElementType("HOLE_EXPR")
    @JvmField val SPLICE_EXPR = BloodElementType("SPLICE_EXPR")
    @JvmField val PINNED_EXPR = BloodElementType("PINNED_EXPR")
    @JvmField val MOVE_EXPR = BloodElementType("MOVE_EXPR")
    @JvmField val OLD_SYNTAX_EXPR = BloodElementType("OLD_SYNTAX_EXPR")
    @JvmField val ERROR_EXPR = BloodElementType("ERROR_EXPR")

    // ---------------------------------------------------------------------
    // Type annotation AST node
    // ---------------------------------------------------------------------

    @JvmField val TYPE_EXPR = BloodElementType("TYPE_EXPR")

    // ---------------------------------------------------------------------
    // Keyword tables
    // ---------------------------------------------------------------------

    /** Hard reserved words: lexed as [KEYWORD], can never be ordinary identifiers. */
    @JvmField val HARD_KEYWORDS: Set<String> = setOf(
        "_", "namespace", "priv", "fn", "struct", "enum", "const", "test", "requires", "ensures",
        "view", "mut", "move", "let", "if", "else", "match", "loop", "for", "recur", "continue",
        "while", "return", "break", "region", "self", "Self", "true", "false",
    )

    /**
     * Contextual words: always lexed as [IDENTIFIER]. The parser wraps them in
     * [CONTEXTUAL_KEYWORD] only where they act as keywords, so they remain
     * usable as ordinary variable, field and member names.
     */
    @JvmField val CONTEXTUAL_WORDS: Set<String> = setOf(
        "is", "as", "in", "where", "from", "needs", "fails", "catch", "extern", "service", "layer",
        "bundle", "default", "trait", "impl", "type", "linear", "defer", "copy", "errdefer",
        "shareable", "pub", "prop",
    )

    /** Contextual words that introduce expression forms (`assert`, `try`, `provide`, ...). */
    @JvmField val EXPR_HEAD_WORDS: Set<String> = setOf(
        "assert", "fail", "try", "provide", "scope", "fork", "all", "race", "quote", "race_ok",
        "with_timeout", "defer", "errdefer",
    )

    /** Contextual words that act as built-in type heads in type position. */
    @JvmField val TYPE_HEAD_WORDS: Set<String> = setOf("dyn", "buf", "simd", "String", "Substring")

    /** Contextual words accepted as modifiers before a top-level declaration. */
    @JvmField val TOP_LEVEL_MODIFIERS: Set<String> = setOf(
        "pub", "priv", "extern", "linear", "shareable", "copy",
    )

    // ---------------------------------------------------------------------
    // Token sets
    // ---------------------------------------------------------------------

    @JvmField val IDENTIFIER_SET: TokenSet = TokenSet.create(IDENTIFIER)
    @JvmField val COMMENT_SET: TokenSet = TokenSet.create(LINE_COMMENT, DOC_COMMENT, SHEBANG)
    @JvmField val WHITESPACE_SET: TokenSet = TokenSet.create(WHITE_SPACE)
    /**
     * All lexical pieces of string literals. Interpolation-hole code tokens
     * (`IDENTIFIER`, keywords, operators, ...) are deliberately NOT in this set
     * so word scanners and references treat them as code, not literal text.
     */
    @JvmField val STRING_LITERAL_SET: TokenSet = TokenSet.create(
        STRING_START, STRING_TEXT, STRING_ESCAPE, STRING_END,
        STRING_INTERP_START, STRING_NAME_START, STRING_INTERP_END,
        RAW_STRING, BYTE_STRING, C_STRING, CHAR,
        // Legacy token types are never emitted by the current lexer; kept in
        // the set until unchanged parser/highlighter code is migrated.
        STRING, BLOCK_STRING,
    )
    @JvmField val LITERAL_SET: TokenSet = TokenSet.create(
        STRING_START, STRING_TEXT, STRING_ESCAPE, STRING_END,
        STRING_INTERP_START, STRING_NAME_START, STRING_INTERP_END,
        RAW_STRING, BYTE_STRING, C_STRING, CHAR, INTEGER, FLOAT, STRING, BLOCK_STRING,
    )

    /** Top-level declarations that are named, renameable elements. */
    @JvmField val TOP_LEVEL_NAMED_TYPES: Set<IElementType> = setOf(
        FN_DECL, STRUCT_DECL, ENUM_DECL, CONST_DECL, TYPE_ALIAS_DECL, TRAIT_DECL,
        SERVICE_DECL, LAYER_DECL, BUNDLE_DECL,
    )

    /** Member declarations that are named, renameable elements. */
    @JvmField val MEMBER_NAMED_TYPES: Set<IElementType> = setOf(FIELD_DECL, VARIANT_DECL, OP_DECL)

    /** Types of all PSI nodes backed by a named element. */
    @JvmField val NAMED_TYPES: Set<IElementType> = TOP_LEVEL_NAMED_TYPES + MEMBER_NAMED_TYPES + setOf(PARAM, TYPE_PARAM, BINDER)

    /** Declarations that can own parameters and type parameters. */
    @JvmField val DECL_OWNER_TYPES: Set<IElementType> = TOP_LEVEL_NAMED_TYPES + setOf(OP_DECL, IMPL_DECL, TEST_DECL)

    /** Kinds that can act as the qualifier of a dotted member path (companions, variants, layers). */
    @JvmField val TYPE_LIKE_KINDS: Set<IElementType> = setOf(
        STRUCT_DECL, ENUM_DECL, TRAIT_DECL, SERVICE_DECL, LAYER_DECL, BUNDLE_DECL, TYPE_ALIAS_DECL,
    )

    /** Strips the `r#` prefix of a raw identifier to obtain its semantic name. */
    fun semanticName(text: String): String = if (text.startsWith("r#")) text.substring(2) else text
}
