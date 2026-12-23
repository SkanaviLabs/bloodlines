package org.bloodlang.intellij.semantics

import com.intellij.psi.PsiElement
import com.intellij.psi.tree.IElementType
import org.bloodlang.intellij.BloodTypes as T
import org.bloodlang.intellij.psi.BloodFile
import org.bloodlang.intellij.resolve.BloodFileModel
import org.bloodlang.intellij.resolve.BloodProjectIndex

/** A lookup context for parsing types written in [file]. */
class BloodTypeContext(
    val file: BloodFile,
    val snapshot: BloodProjectIndex.Snapshot?,
) {
    val model: BloodFileModel get() = BloodFileModel.get(file)
}

internal val PRIMITIVE_TYPE_NAMES: Set<String> = setOf(
    "u8", "u16", "u32", "u64", "u128", "usize",
    "i8", "i16", "i32", "i64", "i128", "isize",
    "f32", "f64", "bool", "char", "str", "String", "Substring", "()",
)

internal val PRELUDE_TYPE_NAMES: Set<String> = setOf(
    "Vec", "Option", "Result", "Map", "Set", "OrderedMap", "Box", "buf", "Shared", "Mutex",
    "Atomic", "Ordering", "NotFound", "Chars", "Bytes", "DirEntry", "Cursor", "TempDir", "OsPath",
    "IoError", "Malformed", "Overflow", "IoKind", "Os", "PrettyOptions", "PutStrOptions",
    "ArgOptions", "Span", "Decoded", "RawOperand", "Host", "Fs", "Stdio", "Env", "Clock",
    "MemFs", "Arena", "Log", "Waker", "Channel", "Sink", "File", "Fd",
)

internal val BUILTIN_TYPE_NAMES: Set<String> = PRIMITIVE_TYPE_NAMES + PRELUDE_TYPE_NAMES

private fun builtinType(name: String, args: List<BloodType>): BloodType? =
    if (name in BUILTIN_TYPE_NAMES) BloodType.Builtin(name, args) else null

/** Parses Blood type expressions out of PSI item ranges into [BloodType]s. */
internal object BloodTypeSyntax {

    fun parseTypeRegion(
        container: PsiElement,
        start: Int,
        endExclusive: Int,
        ctx: BloodTypeContext,
        offset: Int,
        env: Map<String, BloodType> = emptyMap(),
        ownerType: BloodType? = null,
    ): BloodType? {
        val items = BloodPsiNav.significantChildren(container)
        return parseTypeItems(items, start, endExclusive, ctx, offset, env, ownerType)
    }

    fun parseTypeItems(
        items: List<PsiElement>,
        start: Int,
        endExclusive: Int,
        ctx: BloodTypeContext,
        offset: Int,
        env: Map<String, BloodType> = emptyMap(),
        ownerType: BloodType? = null,
    ): BloodType? {
        if (start >= endExclusive || start < 0 || endExclusive > items.size) return null
        val tokens = toTypeTokens(items, start, endExclusive)
        if (tokens.isEmpty()) return null
        val parser = TypeTokenParser(tokens, ctx, offset, env, ownerType)
        return parser.parseType()
    }

    /** Direct type parameter names of a declaration (`<T, U>`). */
    fun typeParamNamesOf(decl: PsiElement): List<String> {
        val result = ArrayList<String>()
        for (list in BloodPsiNav.directChildrenOfType(decl, T.TYPE_PARAM_LIST)) {
            for (param in BloodPsiNav.directChildrenOfType(list, T.TYPE_PARAM)) {
                val name = (param as? org.bloodlang.intellij.psi.BloodNamedElementImpl)?.semanticName
                    ?: BloodMemberNames.nameOf(param)
                if (!name.isNullOrEmpty()) result.add(name)
            }
        }
        return result
    }

    /**
     * Generic type parameters in scope at [element]: type parameters declared by
     * enclosing declarations (functions, impls, traits/services/layers/enums or
     * structs). They map to unresolved [BloodType.TypeParam] values.
     */
    fun typeParamsInScope(element: PsiElement): Map<String, BloodType> {
        val names = LinkedHashSet<String>()
        var current: PsiElement? = element
        while (current != null && current !is org.bloodlang.intellij.psi.BloodFile) {
            val kind = current.node?.elementType
            if (kind in T.DECL_OWNER_TYPES || kind === T.IMPL_DECL || kind in T.TYPE_LIKE_KINDS) {
                names.addAll(typeParamNamesOf(current))
            }
            current = current.parent
        }
        return names.associateWith { BloodType.TypeParam(it) }
    }

    private fun toTypeTokens(items: List<PsiElement>, start: Int, endExclusive: Int): List<TTypeToken> {
        val tokens = ArrayList<TTypeToken>()
        for (i in start until endExclusive) {
            val el = items[i]
            val type = el.node.elementType
            when {
                type === T.REFERENCE_EXPR ->
                    tokens.add(TTypeToken("ident", T.semanticName(el.text), el))
                type === T.CONTEXTUAL_KEYWORD -> {
                    val text = el.text.trim()
                    when (text) {
                        "dyn", "view", "mut", "move" -> tokens.add(TTypeToken("modifier", text, el))
                        "where", "from", "fails", "needs" -> tokens.add(TTypeToken("clause", text, el))
                        else -> tokens.add(TTypeToken("ident", T.semanticName(text), el))
                    }
                }
                type === T.NAME ->
                    tokens.add(TTypeToken("ident", T.semanticName(el.text.trim()), el))
                type === T.KEYWORD -> when (el.text) {
                    "Self" -> tokens.add(TTypeToken("self", "Self", el))
                    "fn" -> tokens.add(TTypeToken("fn", "fn", el))
                    "view", "mut", "move" -> tokens.add(TTypeToken("modifier", el.text, el))
                    else -> tokens.add(TTypeToken("other", el.text, el))
                }
                type === T.LT -> tokens.add(TTypeToken("lt", "<", el))
                type === T.GT -> tokens.add(TTypeToken("gt", ">", el))
                type === T.SHR -> {
                    tokens.add(TTypeToken("gt", ">", el))
                    tokens.add(TTypeToken("gt", ">", el))
                }
                type === T.COMMA -> tokens.add(TTypeToken("comma", ",", el))
                type === T.LPAREN -> tokens.add(TTypeToken("lparen", "(", el))
                type === T.RPAREN -> tokens.add(TTypeToken("rparen", ")", el))
                type === T.LBRACKET -> tokens.add(TTypeToken("lbracket", "[", el))
                type === T.RBRACKET -> tokens.add(TTypeToken("rbracket", "]", el))
                type === T.ARROW -> tokens.add(TTypeToken("arrow", "->", el))
                type === T.DOT -> tokens.add(TTypeToken("dot", ".", el))
                type === T.SEMICOLON -> tokens.add(TTypeToken("semicolon", ";", el))
                type === T.EQ -> tokens.add(TTypeToken("eq", "=", el))
                type === T.IDENTIFIER && el.firstChild == null ->
                    tokens.add(TTypeToken("ident", T.semanticName(el.text), el))
                else -> tokens.add(TTypeToken("other", el.text, el))
            }
        }
        return tokens
    }
}

private class TTypeToken(val kind: String, val text: String, val psi: PsiElement)

private class TypeTokenParser(
    private val tokens: List<TTypeToken>,
    private val ctx: BloodTypeContext,
    private val offset: Int,
    private val env: Map<String, BloodType>,
    private val ownerType: BloodType?,
) {
    private var pos = 0

    private fun peek(offsetFromPos: Int = 0): TTypeToken? = tokens.getOrNull(pos + offsetFromPos)
    private fun kind(): String? = peek()?.kind
    private fun advance(): TTypeToken? = tokens.getOrNull(pos++)

    fun parseType(): BloodType? {
        skipModifiers()
        val primary = parsePrimary() ?: return null
        if (kind() == "arrow") {
            advance()
            val ret = parseType() ?: BloodType.Unknown
            return BloodType.Function(listOf(primary), ret)
        }
        return primary
    }

    private fun skipModifiers() {
        while (true) {
            val k = kind()
            if (k == "modifier") advance() else break
        }
    }

    private fun parsePrimary(): BloodType? {
        skipModifiers()
        val token = peek() ?: return null
        return when (token.kind) {
            "self" -> {
                advance()
                ownerType ?: env["Self"] ?: BloodType.TypeParam("Self")
            }
            "fn" -> parseFnPointer()
            "lparen" -> parseParenType()
            "lbracket" -> parseBracketType()
            "ident" -> parseNamedPath()
            else -> null
        }
    }

    private fun parseFnPointer(): BloodType? {
        advance() // fn
        val params = ArrayList<BloodType>()
        if (kind() == "lparen") {
            advance()
            parseCommaSeparatedUntil("rparen", params)
        }
        var ret: BloodType = BloodType.Unknown
        if (kind() == "arrow") {
            advance()
            ret = parseType() ?: BloodType.Unknown
        }
        return BloodType.Function(params, ret)
    }

    private fun parseParenType(): BloodType? {
        advance() // (
        val items = ArrayList<BloodType>()
        parseCommaSeparatedUntil("rparen", items)
        if (kind() == "arrow") {
            advance()
            val ret = parseType() ?: BloodType.Unknown
            return BloodType.Function(items, ret)
        }
        return when {
            items.isEmpty() -> BloodType.Builtin("()")
            items.size == 1 -> items[0]
            else -> BloodType.Tuple(items)
        }
    }

    private fun parseBracketType(): BloodType? {
        advance() // [
        if (kind() == "rbracket") {
            advance()
            return BloodType.Slice(BloodType.Unknown)
        }
        val element = parseType() ?: BloodType.Unknown
        if (kind() == "semicolon") {
            val size = StringBuilder()
            advance()
            var guard = 0
            while (kind() != null && kind() != "rbracket" && guard++ < 256) {
                size.append(peek()?.text)
                advance()
            }
            if (kind() == "rbracket") advance()
            return BloodType.Array(element, size.toString().takeIf { it.isNotEmpty() })
        }
        if (kind() == "rbracket") advance()
        return BloodType.Slice(element)
    }

    private fun parseCommaSeparatedUntil(closeKind: String, out: MutableList<BloodType>) {
        var guard = 0
        while (guard++ < 512) {
            if (kind() == null) return
            if (kind() == closeKind) {
                advance()
                return
            }
            if (kind() == "comma") {
                advance()
                continue
            }
            val before = pos
            val type = parseType()
            if (type != null) out.add(type)
            if (pos == before) {
                // Could not parse a type (for example a const generic argument);
                // skip one token to guarantee progress.
                advance()
            }
            if (kind() == "comma") {
                advance()
                continue
            }
            if (kind() == closeKind) {
                advance()
                return
            }
            if (pos == before + 1 && type == null) {
                // Skip trailing tokens conservatively until the close delimiter.
            }
        }
    }

    private fun parseNamedPath(): BloodType? {
        val first = advance() ?: return null
        val segments = ArrayList<String>()
        segments.add(first.text)
        while (kind() == "dot" && peek(1)?.kind == "ident") {
            advance() // .
            segments.add(advance()!!.text)
        }
        val args = ArrayList<BloodType>()
        if (kind() == "lt") {
            advance()
            var guard = 0
            while (guard++ < 256) {
                if (kind() == null) break
                if (kind() == "gt") {
                    advance()
                    break
                }
                if (kind() == "comma") {
                    advance()
                    continue
                }
                val before = pos
                val arg = parseType()
                if (arg != null) args.add(arg)
                if (pos == before) {
                    advance()
                }
            }
        }
        return resolveNamed(segments, args)
    }

    private fun resolveNamed(segments: List<String>, args: List<BloodType>): BloodType? {
        if (segments.isEmpty()) return null
        if (segments.size == 1) {
            val name = segments[0]
            env[name]?.let { return it }
            val decl = BloodLookup.resolveTypePath(segments, offset, ctx.file, ctx.model, ctx.snapshot)
            if (decl != null && decl.kind in T.TYPE_LIKE_KINDS) {
                return BloodType.Resolved(decl.element, args)
            }
            builtinType(name, args)?.let { return it }
            return null
        }
        val decl = BloodLookup.resolveTypePath(segments, offset, ctx.file, ctx.model, ctx.snapshot)
        if (decl != null && decl.kind in T.TYPE_LIKE_KINDS) {
            return BloodType.Resolved(decl.element, args)
        }
        if (segments.first() == "std") {
            return BloodType.Builtin(segments.last(), args)
        }
        val namespace = ctx.model.namespaceAt(offset)
        if (namespace.isNotEmpty()) {
            val relative = BloodLookup.resolveTypePath(
                listOf(namespace) + segments, offset, ctx.file, ctx.model, ctx.snapshot,
            )
            if (relative != null && relative.kind in T.TYPE_LIKE_KINDS) {
                return BloodType.Resolved(relative.element, args)
            }
        }
        val last = segments.last()
        builtinType(last, args)?.let { return it }
        return null
    }
}
