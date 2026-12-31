// Copyright 2026 Stanislav Yurin, AI Security Engineering LLC d/b/a Skanavi
// SPDX-License-Identifier: Apache-2.0

package org.bloodlang.intellij.parser

import com.intellij.lang.PsiBuilder
import com.intellij.lang.PsiBuilder.Marker
import com.intellij.openapi.progress.ProgressManager
import com.intellij.psi.tree.IElementType
import org.bloodlang.intellij.BloodTypes as T

/** The file itself, its declarations, and everything that belongs to a signature. */
internal class BloodDeclarationParser(b: PsiBuilder) : BloodControlFlowParser(b) {

    /** The declaration a function belongs to, which decides what its signature may say. */
    private enum class Owner { FILE, TRAIT, IMPL, SERVICE, EXTERN, LAYER }

    /** Names of the attributes read before the current declaration, member or parameter. */
    private var attributes: List<String> = emptyList()

    /** Whether a parameter of the last parameter list is a closure whose `fails E` is passed on. */
    private var parametersForward: Boolean = false

    // ---------------------------------------------------------------------
    // File
    // ---------------------------------------------------------------------

    fun parseFile() {
        if (isManifest()) {
            parseExpression()
            if (!atFileEnd()) error("expected end of file after the value")
        }
        while (!atFileEnd()) {
            ProgressManager.checkCanceled()
            parseAttributes(item = true)
            parseItem()
        }
    }

    /**
     * Whether the file is a manifest such as `Package { .. }`: one constructed value and no
     * declarations. No declaration starts with a capitalized name.
     */
    private fun isManifest(): Boolean {
        val name = if (at(T.DOT)) pos + 1 else pos
        return isPlainWord(name) && word(name)!!.first().isUpperCase() && kind(name + 1) === T.LBRACE
    }

    private fun parseItem() {
        if (atKeyword("namespace")) {
            parseNamespace()
            return
        }
        val m = mark()
        val visibility = parseVisibility()
        if (atContextual("copy")) {
            error("the `copy` modifier was removed; write `@derive(Copy)` above the declaration instead")
            wrapContextual()
        }
        val linear = atContextual("linear")
        if (linear) wrapContextual()
        val shareable = atContextual("shareable")
        if (shareable) wrapContextual()
        val extern = atContextual("extern")
        if (extern) wrapContextual()
        when {
            linear && !atKeyword("struct") && !atKeyword("enum") -> error("`linear` applies to a struct or enum")
            (shareable || extern) && !atContextual("service") -> error("expected `service` after `${tokenText(pos - 1)}`")
            "sealed" in attributes && extern -> error("`@sealed` is not allowed on an `extern service`")
            "sealed" in attributes && !atKeyword("struct") && !atContextual("trait") && !atContextual("service") ->
                error(SEALED_TARGET)
            visibility == "pub" && atContextual("impl") -> error("an `impl` cannot be marked `pub`; omit `pub`")
        }
        val type = parseDeclaration(extern)
        if (type != null) {
            m?.done(type)
            return
        }
        m?.drop()
        if (atFileEnd()) {
            error("expected a declaration")
            return
        }
        skipAsError("expected a declaration")
        while (!atFileEnd() && !newlineBefore() && !eat(T.SEMICOLON)) skipTokenTree()
    }

    /** Parses the declaration whose keyword is at the cursor, and returns its node type. */
    private fun parseDeclaration(extern: Boolean): IElementType? {
        val keyword = word(pos)
        if (at(T.KEYWORD)) {
            when (keyword) {
                "fn" -> {
                    parseFunction(Owner.FILE)
                    return T.FN_DECL
                }
                "struct" -> {
                    advance()
                    parseDeclarationName()
                    parseTypeParameters(defaults = true)
                    if (atBody("struct")) parseFieldList()
                    return T.STRUCT_DECL
                }
                "enum" -> {
                    advance()
                    parseDeclarationName()
                    parseTypeParameters(defaults = true)
                    if (atBody("enum")) parseVariantList()
                    return T.ENUM_DECL
                }
                "const" -> {
                    parseConst()
                    return T.CONST_DECL
                }
                "test" -> {
                    advance()
                    parseTest(property = false)
                    return T.TEST_DECL
                }
            }
            return null
        }
        if (!at(T.IDENTIFIER)) return null
        when (keyword) {
            "type" -> {
                wrapContextual()
                parseTypeAlias()
                return T.TYPE_ALIAS_DECL
            }
            "trait" -> {
                wrapContextual()
                parseDeclarationName()
                parseTypeParameters(defaults = true)
                if (atBody("trait")) parseMembers(Owner.TRAIT)
                return T.TRAIT_DECL
            }
            "service" -> {
                wrapContextual()
                parseDeclarationName()
                if (atContextual("default")) {
                    wrapContextual()
                    parseType()
                }
                if (atBody("service")) parseMembers(if (extern) Owner.EXTERN else Owner.SERVICE)
                return T.SERVICE_DECL
            }
            "layer" -> {
                wrapContextual()
                parseLayer()
                return T.LAYER_DECL
            }
            "bundle" -> {
                wrapContextual()
                parseDeclarationName()
                if (expect(T.EQ, "=")) parseBundleItems() else recoverToLineEnd()
                return T.BUNDLE_DECL
            }
            "impl" -> {
                wrapContextual()
                parseImpl()
                return T.IMPL_DECL
            }
            "prop" -> {
                wrapContextual()
                parseTest(property = true)
                return T.TEST_DECL
            }
        }
        return null
    }

    private fun parseNamespace() {
        val m = mark()
        advance()
        if (atName()) {
            advance()
            while (eat(T.DOT)) {
                if (!isMemberName(pos) || at(T.INTEGER)) {
                    error("expected a namespace segment after `.`")
                    break
                }
                advance()
            }
        } else {
            error("expected a namespace name after `namespace`")
        }
        m?.done(T.NAMESPACE_DECL)
        endItem()
    }

    /** Requires what ends a declaration without a body: `;`, a line break, a `}` or the end of the file. */
    private fun endItem() {
        if (eat(T.SEMICOLON) || newlineBefore() || at(T.RBRACE) || atEnd()) return
        error("expected a newline or `;`")
        recoverToLineEnd()
    }

    /** Moves to the `{` of a declaration's body; reports and skips what stands before it on the line. */
    private fun atBody(what: String): Boolean {
        if (at(T.LBRACE)) return true
        error("expected `{` for $what body")
        return recoverToBody()
    }

    private fun recoverToBody(): Boolean {
        while (!atEnd() && !at(T.LBRACE) && !at(T.RBRACE) && !newlineBefore()) {
            if (eat(T.SEMICOLON)) return false
            skipTokenTree()
        }
        return at(T.LBRACE)
    }

    // ---------------------------------------------------------------------
    // Attributes, visibility and names
    // ---------------------------------------------------------------------

    /** Attributes before a declaration of the file ([item]) or before a member, field, variant or parameter. */
    private fun parseAttributes(item: Boolean = false) {
        if (!at(T.AT)) {
            attributes = emptyList()
            return
        }
        val names = ArrayList<String>()
        while (at(T.AT)) {
            val name = parseAttribute()
            if (name == "sealed") {
                when {
                    !item -> error(SEALED_TARGET)
                    name in names -> error("duplicate `@sealed` attribute")
                    kind(pos - 1) === T.RPAREN -> error("`@sealed` takes no arguments")
                }
            }
            names.add(name)
        }
        attributes = names
    }

    /**
     * Parses `@name(key: value, ..)` and returns the name. The arguments speak about the declaration
     * after them, not about names in scope, so they stay plain leaves; the grammar is only checked.
     */
    private fun parseAttribute(): String {
        val m = mark()
        advance() // @
        val name = StringBuilder()
        if (atName()) {
            name.append(tokenText(pos))
            advance()
            while (eat(T.DOT)) {
                if (!isMemberName(pos)) {
                    error("expected an attribute name after `.`")
                    break
                }
                name.append('.').append(tokenText(pos))
                advance()
            }
        } else {
            error("expected an attribute name after `@`")
        }
        if (at(T.LPAREN)) {
            val close = closerOf(pos)
            if (close < 0) {
                error("unclosed delimiter (missing `)`)")
                recoverToLineEnd()
            } else {
                advanceOpaque(close + 1, firstProblem { parseAttributeArguments() })
            }
        }
        m?.done(T.ATTRIBUTE)
        return name.toString()
    }

    private fun parseAttributeArguments() {
        val close = closerOf(pos)
        advance() // (
        parseItems(T.RPAREN, ")", close) {
            if (atName() && kind(pos + 1) === T.COLON) {
                advance()
                advance()
            }
            parseExpression()
        }
    }

    /** `pub` or `priv`, which is returned; a field or variant may itself be named `pub`. */
    private fun parseVisibility(): String? {
        var found: String? = null
        while (atKeyword("priv") || atContextual("pub") && word(pos + 1) != null && !newlineBefore(pos + 1)) {
            if (found != null) error("`pub` and `priv` are visibility markers; write at most one")
            found = tokenText(pos)
            wrapContextual()
        }
        return found
    }

    /**
     * Parses a declared name. The owner before a companion's last segment (`Line` in
     * `fn Line.total`) is a reference.
     */
    private fun parseDeclarationName() {
        if (!atName()) {
            error("expected a declaration name")
            return
        }
        while (kind(pos + 1) === T.DOT) {
            wrapReference()
            advance() // .
            if (!isMemberName(pos)) {
                error("expected a name after `.`")
                return
            }
        }
        wrapName()
    }

    // ---------------------------------------------------------------------
    // Functions
    // ---------------------------------------------------------------------

    private fun parseFunction(owner: Owner) {
        val bound = owner == Owner.EXTERN && attributes.any { it in BINDING_ATTRIBUTES }
        advance() // fn
        if (owner != Owner.FILE && atName() && kind(pos + 1) === T.DOT) {
            error("a member's name cannot be qualified with `.`: write it without the prefix")
        }
        parseDeclarationName()
        if (owner == Owner.EXTERN && at(T.LT)) error("an extern function takes no type parameters")
        parseTypeParameters(defaults = false)
        parametersForward = false
        if (at(T.LPAREN)) parseParameterList(owner) else error("expected `(`, found ${foundText()}")
        val forwards = parametersForward && owner != Owner.TRAIT && owner != Owner.SERVICE && owner != Owner.EXTERN
        if (eat(T.ARROW) && !parseType()) recoverToBody()
        parseFromClause(owner)
        parseRows(forwards, needs = owner != Owner.EXTERN)
        if (atContextual("where")) {
            error("a function takes no `where` clause; write bounds inline on the type parameter, e.g. fn f<T: Trait>(...)")
            recoverToBody()
        }
        parseContracts()
        when {
            owner == Owner.EXTERN -> {
                if (!bound) parseExternSymbol()
                else if (at(T.EQ)) error("a binding attribute replaces `= \"symbol\"`")
                endItem()
            }
            at(T.EQ) -> {
                parseIntrinsic()
                endItem()
            }
            at(T.LBRACE) -> parseBlock()
            owner == Owner.FILE -> {
                error("expected `{` for function body")
                if (recoverToBody()) parseBlock()
            }
            else -> endItem()
        }
    }

    /** `= "symbol"`. */
    private fun parseExternSymbol() {
        if (!expect(T.EQ, "=")) return
        if (at(T.STRING_START)) parseString(interpolated = false)
        else if (at(T.RAW_STRING)) parseLiteralToken()
        else error("expected a literal C symbol")
    }

    /** `= @intrinsic("name")`. */
    private fun parseIntrinsic() {
        advance() // =
        if (!at(T.AT) || !isContextual(pos + 1, "intrinsic") || kind(pos + 2) !== T.LPAREN || kind(pos + 3) !== T.STRING_START) {
            error("expected `@intrinsic(\"name\")`")
            if (!at(T.AT)) return
        }
        parseAttribute()
    }

    /** `from a, b` or `from { a, b }`: the parameters a held result holds. */
    private fun parseFromClause(owner: Owner) {
        if (!atContextual("from")) return
        if (owner == Owner.IMPL || owner == Owner.LAYER) {
            error("an impl or layer op is held to the row its trait or service wrote, so drop `from` here")
        }
        wrapContextual()
        if (at(T.LBRACE)) {
            parseNameList()
            return
        }
        do {
            if (!atName()) {
                error("expected a parameter name after `from`")
                return
            }
            wrapReference()
        } while (eat(T.COMMA))
    }

    /** `needs { .. } fails { .. }`, in this order. */
    private fun parseRows(forwards: Boolean, needs: Boolean) {
        if (atContextual("needs")) {
            if (!needs) error("an extern function declares no `needs`")
            parseRow(forwards = false)
        }
        if (!atContextual("fails")) return
        parseRow(forwards)
        if (atContextual("needs")) {
            error("`fails { ... }` must follow `needs { ... }`; write `needs { ... } fails { ... }`")
            parseRow(forwards = false)
        }
    }

    /**
     * One row of paths. In a function that [forwards] a closure's failures the row names them as
     * `E`, alone or among the declared ones.
     */
    private fun parseRow(forwards: Boolean) {
        wrapContextual()
        if (forwards && atContextual("E")) {
            wrapReference()
            return
        }
        if (!at(T.LBRACE)) {
            if (atName()) parseTypePath()
            error("the names of a row go in braces, as in `fails { E }`")
            return
        }
        val close = closerOf(pos)
        advance()
        var passesOn = false
        parseItems(T.RBRACE, "}", close) {
            if (!atName()) {
                error("expected a name")
                false
            } else {
                if (atContextual("E") && kind(pos + 1) !== T.DOT) passesOn = true
                parseTypePath()
                true
            }
        }
        if (forwards && !passesOn) error("expected `E` in the row of a function that forwards a closure's failures")
    }

    private fun parseContracts() {
        while (atKeyword("requires") || atKeyword("ensures")) {
            val promise = atKeyword("ensures")
            advance()
            if (at(T.LBRACE) && !(promise && closureHeader() != ClosureHeader.NONE)) error("expected contract condition")
            else parseExpression(literals = false)
        }
    }

    private fun parseParameterList(owner: Owner) {
        val list = mark()
        val close = closerOf(pos)
        advance() // (
        var defaults = false
        var closureAfterDefaults = false
        var callerAfterDefaults = false
        parseItems(T.RPAREN, ")", close) {
            if (at(T.ELLIPSIS)) {
                if (owner != Owner.EXTERN) error("only an extern function takes C variadic parameters")
                advance()
            }
            parseAttributes()
            if (owner == Owner.EXTERN && attributes.any { it != "ptr" }) error("an extern op parameter takes only @ptr")
            val caller = attributes.any { it == "caller" || it == "std.caller" }
            val plain = attributes.isEmpty() && !atKeyword("mut") && !atKeyword("move")
            val mutable = atKeyword("mut")
            val start = pos
            if (!parseParameter()) return@parseItems false
            val closure = typeShape == TypeShape.CLOSURE || typeShape == TypeShape.FORWARDING_CLOSURE
            if (typeShape == TypeShape.FORWARDING_CLOSURE) parametersForward = true
            if (callerAfterDefaults) error("default parameters must be trailing")
            if (at(T.EQ)) {
                when {
                    owner == Owner.EXTERN -> error("an `extern service` operation cannot have default parameter values")
                    owner != Owner.FILE && owner != Owner.TRAIT && owner != Owner.SERVICE ->
                        error("default parameter values are only allowed on `fn`, `trait`, and `service` declarations")
                    mutable -> error("a `mut` parameter cannot have a default value")
                    attributes.isNotEmpty() -> error("a parameter with a default value cannot carry attributes")
                    closureAfterDefaults -> error("default parameters must be trailing")
                }
                defaults = true
                advance()
                return@parseItems parseExpression()
            }
            if (defaults) {
                when {
                    caller -> callerAfterDefaults = true
                    owner == Owner.FILE && closure && plain && !closureAfterDefaults -> closureAfterDefaults = true
                    else -> error("default parameters must be trailing")
                }
            }
            pos > start
        }
        list?.done(T.PARAM_LIST)
    }

    /** One parameter without its default value. */
    private fun parseParameter(): Boolean {
        parseParameterModifier()
        when {
            isParameterPattern() -> {
                parseParameterPattern()
                return true
            }
            atKeyword("_") -> {
                advance()
                return parseParameterType()
            }
            atKeyword("self") -> {
                error("`self` is a keyword; name the parameter, as in `r#self: Self`")
                advance()
                return !at(T.COLON) || parseParameterType()
            }
            atName() -> {
                val m = mark()
                wrapName()
                val parsed = parseParameterType()
                m?.done(T.PARAM)
                return parsed
            }
            else -> {
                error("expected a parameter")
                return false
            }
        }
    }

    private fun parseParameterType(): Boolean = expect(T.COLON, ":") && parseType()

    /** `<T: A + ?B, U = D>`, when present; only some declarations allow [defaults]. */
    private fun parseTypeParameters(defaults: Boolean) {
        if (!at(T.LT)) return
        val list = mark()
        advance()
        var sawDefault = false
        while (true) {
            if (!atName()) {
                error("expected a type parameter name")
                break
            }
            val parameter = mark()
            wrapName()
            parameter?.done(T.TYPE_PARAM)
            if (eat(T.COLON) && !parseBounds()) break
            if (at(T.EQ)) {
                if (!defaults) error("default type arguments are only allowed on `struct`, `enum` and `trait` declarations")
                sawDefault = true
                advance()
                if (!parseType()) break
            } else if (sawDefault) {
                error("type parameters with defaults must be trailing")
            }
            val comma = eat(T.COMMA)
            if (eat(T.GT)) {
                list?.done(T.TYPE_PARAM_LIST)
                return
            }
            if (!comma && !newlineBefore()) {
                error("expected `,` or `>` in type parameter list")
                break
            }
        }
        while (!atEnd() && !at(T.GT) && !at(T.LPAREN) && !at(T.LBRACE) && !at(T.EQ) && !newlineBefore()) skipTokenTree()
        eat(T.GT)
        list?.done(T.TYPE_PARAM_LIST)
    }

    private fun parseBounds(): Boolean {
        do {
            eat(T.QUESTION)
            if (!isTypeName(pos)) {
                error("expected a trait bound")
                return false
            }
            if (!parseType()) return false
        } while (eat(T.PLUS))
        return true
    }

    // ---------------------------------------------------------------------
    // Data declarations
    // ---------------------------------------------------------------------

    private fun parseFieldList() {
        val list = mark()
        val close = closerOf(pos)
        advance() // {
        parseItems(T.RBRACE, "}", close, ::parseField)
        list?.done(T.FIELD_LIST)
    }

    private fun parseField(): Boolean {
        parseAttributes()
        val m = mark()
        parseVisibility()
        if (!atName()) {
            m?.drop()
            error("expected a field declaration")
            return false
        }
        wrapName()
        var parsed = false
        if (at(T.COLON)) {
            advance()
            parsed = parseType() && (!eat(T.EQ) || parseExpression())
        } else {
            error("expected `:` after field name")
        }
        m?.done(T.FIELD_DECL)
        return parsed
    }

    /** The braces of an enum; the opening one stays outside of the [T.VARIANT_LIST]. */
    private fun parseVariantList() {
        val close = closerOf(pos)
        advance() // {
        val list = mark()
        parseItems(T.RBRACE, "}", close, ::parseVariant)
        list?.done(T.VARIANT_LIST)
    }

    private fun parseVariant(): Boolean {
        parseAttributes()
        val m = mark()
        parseVisibility()
        if (!atName()) {
            m?.drop()
            error("expected an enum variant")
            return false
        }
        wrapName()
        if (at(T.LBRACE)) {
            parseFieldList()
        } else if (at(T.LPAREN)) {
            if (kind(pos + 1) === T.RPAREN) error("a variant without fields is written without parentheses")
            val close = closerOf(pos)
            advance()
            parseItems(T.RPAREN, ")", close) { parseType() }
        }
        m?.done(T.VARIANT_DECL)
        return true
    }

    private fun parseConst() {
        advance() // const
        parseDeclarationName()
        val typed = expect(T.COLON, ":") && parseType()
        if (eat(T.EQ)) {
            parseExpression()
            endItem()
        } else {
            if (typed) error("expected `=` in constant declaration")
            recoverToLineEnd()
        }
    }

    private fun parseTypeAlias() {
        parseDeclarationName()
        if (at(T.LT)) {
            error("a type alias takes no type parameters")
            parseTypeParameters(defaults = false)
        }
        if (!eat(T.EQ)) {
            error("expected `=` in type declaration")
            recoverToLineEnd()
            return
        }
        if (parseType() && atContextual("where")) {
            wrapContextual()
            parseExpression()
        }
        endItem()
    }

    /** `{ A, B }` after `bundle Name =`. */
    private fun parseBundleItems() {
        if (!at(T.LBRACE)) {
            error("expected `{ ... }` for bundle members")
            recoverToLineEnd()
            return
        }
        val close = closerOf(pos)
        advance()
        if (at(T.RBRACE)) error("a bundle names at least one layer")
        parseItems(T.RBRACE, "}", close) { parseType() }
        endItem()
    }

    private fun parseTest(property: Boolean) {
        if (atEmptyString()) error("${if (property) "property" else "test"} name cannot be empty")
        if (at(T.STRING_START)) parseString(interpolated = false)
        else if (at(T.RAW_STRING)) parseLiteralToken()
        else error("expected a quoted ${if (property) "property" else "test"} title")
        if (at(T.LPAREN)) parseParameterList(Owner.IMPL)
        if (atContextual("where")) {
            if (!property) error("`where` preconditions are only allowed on `prop` declarations")
            wrapContextual()
            parseExpression(literals = false)
        }
        if (atContextual("provide")) parseProvide() else if (atBody(if (property) "property" else "test")) parseBlock()
    }

    private fun atEmptyString(): Boolean =
        at(T.STRING_START) && kind(pos + 1) === T.STRING_END ||
            at(T.RAW_STRING) && tokenText(pos).removePrefix("r").trim('#') == "\"\""

    // ---------------------------------------------------------------------
    // Declarations with members
    // ---------------------------------------------------------------------

    /** `layer Name(params): Service, .. needs { .. } { .. }`; `layer Name = { .. }` is an older bundle. */
    private fun parseLayer() {
        parseDeclarationName()
        if (eat(T.EQ)) {
            parseBundleItems()
            return
        }
        if (at(T.LPAREN)) parseParameterList(Owner.LAYER)
        if (expect(T.COLON, ":")) {
            do {
                val parsed = parseType()
                if (parsed && typeShape == TypeShape.TUPLE) error("a layer's service is a name; a bundle is `bundle Name = { A, B }`")
            } while (parsed && eat(T.COMMA))
        }
        parseRows(forwards = false, needs = true)
        if (atBody("layer")) parseMembers(Owner.LAYER)
    }

    private fun parseImpl() {
        parseTypeParameters(defaults = false)
        if (parseType()) {
            if (eatKeyword("for")) parseType() else error("expected `for` in impl declaration")
        }
        if (atContextual("needs")) {
            error("impl blocks cannot declare `needs`; use a `service` and `layer` for operations that need a capability")
            parseRow(forwards = false)
        }
        if (eat(T.SEMICOLON)) return
        if (atBody("impl")) parseMembers(Owner.IMPL)
    }

    /** The members between the braces, which are direct children of the declaration. */
    private fun parseMembers(owner: Owner) {
        advance() // {
        if (owner == Owner.EXTERN && at(T.RBRACE)) error("expected an extern service function")
        while (!eat(T.RBRACE)) {
            ProgressManager.checkCanceled()
            val declaration = declarationWord()
            if (atEnd() || declaration != null && declaration != "fn") {
                error("expected `}` at end of member body")
                return
            }
            when {
                at(T.DOTDOT) -> {
                    if (owner != Owner.LAYER) error("only a layer can forward operations with `..`")
                    advance()
                    if (!at(T.RBRACE)) error("write `..` once, last, immediately before the layer's closing brace")
                }
                owner == Owner.LAYER && atKeyword("let") -> {
                    parseLayerState()
                    endItem()
                }
                owner == Owner.LAYER && (atContextual("defer") || atContextual("errdefer")) -> {
                    parseCleanup()
                    endItem()
                }
                else -> parseMember(owner)
            }
        }
    }

    private fun parseMember(owner: Owner) {
        parseAttributes()
        val m: Marker? = mark()
        val visibility = parseVisibility()
        if (atKeyword("fn")) {
            if (visibility != null && (owner == Owner.IMPL || owner == Owner.LAYER)) {
                val (kind, declaration) = if (owner == Owner.IMPL) "impl" to "trait" else "layer" to "service"
                error("a $kind operation cannot be marked `$visibility`; visibility is declared on the `$declaration`")
            }
            parseFunction(owner)
            m?.done(T.OP_DECL)
            return
        }
        m?.drop()
        error("expected a member declaration")
        if (!at(T.RBRACE) && !atEnd()) {
            skipTokenTree()
            recoverToLineEnd()
        }
    }

    /** A layer's state, `let name: T = value`; its type is required. */
    private fun parseLayerState() {
        val m = mark()
        advance() // let
        if (atName()) declareBinder() else error("expected a name after `let`")
        if (at(T.COLON)) {
            advance()
            parseType()
        } else {
            error("a layer's `let` needs a type: write `let name: T = ...`")
        }
        if (expect(T.EQ, "=")) parseExpression() else recoverToLineEnd()
        m?.done(T.LET_DECL)
    }

    private companion object {
        const val SEALED_TARGET = "`@sealed` is only allowed on a `trait`, `service`, or `struct`"

        /** Attributes that bind an extern function in place of `= "symbol"`. */
        val BINDING_ATTRIBUTES = setOf("objc", "objc_super", "objc_class", "objc_block", "c_symbol", "indirect")
    }
}
