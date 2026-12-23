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

    /** Ordinary `"..."` string (may contain literal newlines and `$name` / `${expr}` interpolation). */
    @JvmField val STRING = BloodTokenType("STRING")

    /** Raw string `r"..."` or `r#"..."#` (verbatim, no escapes or interpolation; may span lines). */
    @JvmField val RAW_STRING = BloodTokenType("RAW_STRING")

    /** Block string `""" ... """` (multi-line, may span lines; emitted in one token per line). */
    @JvmField val BLOCK_STRING = BloodTokenType("BLOCK_STRING")

    /** Byte string `b"..."` (no interpolation). */
    @JvmField val BYTE_STRING = BloodTokenType("BYTE_STRING")

    /** C string `c"..."` (no interpolation). */
    @JvmField val C_STRING = BloodTokenType("C_STRING")

    /** Hash pin `@#<hex digits>`: references a definition at an exact content hash. */
    @JvmField val PIN = BloodTokenType("PIN")

    /** `$`: quote splice / typed-hole marker (a single character; `$name` is DOLLAR + IDENTIFIER). */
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
    @JvmField val STRING_LITERAL_SET: TokenSet = TokenSet.create(STRING, RAW_STRING, BLOCK_STRING, BYTE_STRING, C_STRING, CHAR)
    @JvmField val LITERAL_SET: TokenSet = TokenSet.create(STRING, RAW_STRING, BLOCK_STRING, BYTE_STRING, C_STRING, CHAR, INTEGER, FLOAT)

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
