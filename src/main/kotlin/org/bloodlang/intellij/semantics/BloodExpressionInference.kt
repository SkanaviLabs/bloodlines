package org.bloodlang.intellij.semantics

import com.intellij.psi.PsiElement
import com.intellij.psi.PsiFile
import com.intellij.psi.tree.IElementType
import org.bloodlang.intellij.BloodTypes as T
import org.bloodlang.intellij.psi.BloodFile
import org.bloodlang.intellij.psi.BloodNamedElementImpl
import org.bloodlang.intellij.psi.BloodReferenceExprImpl
import org.bloodlang.intellij.resolve.BloodFileModel
import org.bloodlang.intellij.resolve.BloodTopLevelDecl

/**
 * Native, read-action-safe type inference for Blood expressions.
 *
 * The plugin's parser deliberately builds a flat structural tree rather than
 * an expression AST, so this engine reconstructs the small amount of
 * expression structure needed for inference from the sibling token sequence:
 * identifiers/member chains, call and index suffixes, parenthesised
 * expressions, struct literals, literals and `self`/`Self`. Anything it cannot
 * understand degrades to `null`/`Unknown`; it never guesses a target from an
 * unrelated same-named declaration.
 */
internal class BloodExpressionInference(private val session: BloodSemanticSession) {

    private val members: BloodMemberResolver get() = session.members
    private val binderCache = HashMap<PsiElement, BloodType?>()
    private val binderVisiting = HashSet<PsiElement>()
    private val refCache = HashMap<PsiElement, BloodReceiver?>()
    private val refVisiting = HashSet<PsiElement>()
    private val expectedVisiting = HashSet<PsiElement>()
    private val catchFailureCache = HashMap<PsiElement, List<BloodType>>()

    // ------------------------------------------------------------------
    // Public API
    // ------------------------------------------------------------------

    fun inferReceiverBeforeDot(dot: PsiElement): BloodReceiver? {
        val container = dot.parent ?: return null
        val items = BloodPsiNav.significantChildren(container)
        val prev = BloodPsiNav.prevSignificant(dot) ?: return null
        val index = items.indexOfFirst { it === prev }
        if (index < 0) return null
        return inferAt(items, index, container)
    }

    fun inferReceiverAt(element: PsiElement): BloodReceiver? {
        val container = element.parent ?: return null
        val items = BloodPsiNav.significantChildren(container)
        val index = items.indexOfFirst { it === element }
        if (index < 0) return null
        return inferAt(items, index, container)
    }

    /** Infer the value type of a reference expression (used by tests/diagnostics). */
    fun inferReferenceType(reference: BloodReferenceExprImpl): BloodType? {
        val receiver = inferReferenceWithItems(reference) ?: return null
        return receiver.asValueType()
    }

    fun inferReferenceReceiver(reference: BloodReferenceExprImpl): BloodReceiver? = inferReferenceWithItems(reference)

    private fun inferReferenceWithItems(reference: BloodReferenceExprImpl): BloodReceiver? {
        val cached = refCache[reference]
        if (refCache.containsKey(reference)) return cached
        val container = reference.parent ?: return null
        val items = BloodPsiNav.significantChildren(container)
        val index = items.indexOfFirst { it === reference }
        if (index < 0) return null
        val result = inferAt(items, index, container)
        refCache[reference] = result
        return result
    }

    fun inferBindingType(element: PsiElement): BloodType? {
        if (binderCache.containsKey(element)) return binderCache[element]
        if (!binderVisiting.add(element)) return null
        val computed = try {
            computeBindingType(element)
        } finally {
            binderVisiting.remove(element)
        }
        binderCache[element] = computed
        return computed
    }

    fun receiverForLocal(element: PsiElement): BloodReceiver =
        BloodReceiver.Value(inferBindingType(element) ?: BloodType.Unknown)

    fun receiverForTopLevel(decl: BloodTopLevelDecl): BloodReceiver {
        val element = decl.element
        return when {
            decl.kind in T.TYPE_LIKE_KINDS -> BloodReceiver.TypeQualifier(BloodType.Resolved(element))
            decl.kind === T.FN_DECL -> BloodReceiver.FunctionValue(
                BloodCallable(element, decl.file as? BloodFile ?: session.file),
            )
            decl.kind === T.CONST_DECL -> BloodReceiver.Value(topLevelConstType(element) ?: BloodType.Unknown)
            else -> BloodReceiver.Value(BloodType.Unknown)
        }
    }

    fun ownerTypeAt(element: PsiElement): BloodType? {
        var current: PsiElement? = element.parent
        while (current != null && current !is PsiFile) {
            when (current.node?.elementType) {
                T.OP_DECL -> return ownerTypeOfOp(current)
                T.FN_DECL -> {
                    val named = current as? BloodNamedElementImpl
                    if (named != null && named.isCompanion) return companionOwnerType(named)
                    return null
                }
                T.IMPL_DECL -> return implTargetType(current)
                else -> {}
            }
            current = current.parent
        }
        return null
    }

    // ------------------------------------------------------------------
    // Expression reconstruction
    // ------------------------------------------------------------------

    private fun inferAt(items: List<PsiElement>, index: Int, container: PsiElement): BloodReceiver? {
        if (index < 0 || index >= items.size) return null
        val element = items[index]
        val type = element.node?.elementType ?: return null
        return when {
            type === T.STRUCT_LITERAL -> inferStructLiteralSuffix(items, index, container, element)
            type === T.REFERENCE_EXPR && element is BloodReferenceExprImpl ->
                inferReferenceAt(items, index, container, element)
            type === T.RPAREN -> inferParenOrCall(items, index, container)
            type === T.RBRACKET -> inferBracket(items, index, container)
            type === T.MATCH_EXPR -> inferMatchResult(element)
            type === T.IF_EXPR -> inferIfResult(element)
            type === T.BLOCK -> inferBlockResult(element)
            type === T.LOOP_EXPR || type === T.FOR_EXPR || type === T.WHILE_EXPR -> inferLoopBreakResult(element)
            // Ordinary and block strings (including interpolation holes) are a
            // STRING_LITERAL composite; raw/byte/C strings stay opaque leaves.
            type === T.STRING_LITERAL -> BloodReceiver.Value(BloodType.Builtin("str"))
            type === T.KEYWORD -> inferKeyword(element)
            type === T.INTEGER || type === T.FLOAT || type === T.CHAR || type === T.STRING ||
                type === T.RAW_STRING || type === T.BLOCK_STRING || type === T.BYTE_STRING ||
                type === T.C_STRING -> BloodReceiver.Value(literalType(element, type))
            type === T.IDENTIFIER && element.firstChild == null && element.text == "_" -> null
            else -> null
        }
    }

    private fun inferKeyword(element: PsiElement): BloodReceiver? = when (element.text) {
        "self" -> BloodReceiver.Value(ownerTypeAt(element) ?: BloodType.Unknown)
        "Self" -> BloodReceiver.TypeQualifier(ownerTypeAt(element) ?: BloodType.Unknown)
        "true", "false" -> BloodReceiver.Value(BloodType.Builtin("bool"))
        else -> null
    }

    /**
     * Best-effort result type of a `match` expression: all arm bodies that
     * infer to the same type produce that type; mixed or unknown arms produce
     * no type rather than guessing.
     */
    private fun inferMatchResult(matchNode: PsiElement): BloodReceiver? {
        val arms = BloodPsiNav.directChildrenOfType(matchNode, T.MATCH_ARM)
        if (arms.isEmpty()) return null
        val armTypes = ArrayList<BloodType>()
        for (arm in arms) {
            val armItems = BloodPsiNav.significantChildren(arm)
            var arrow = -1
            for (i in armItems.indices) {
                if (armItems[i].node.elementType === T.FAT_ARROW) {
                    arrow = i
                    break
                }
            }
            if (arrow < 0 || arrow + 1 >= armItems.size) return null
            val armType = inferAt(armItems, armItems.size - 1, arm)?.asValueType()
            if (armType == null || armType == BloodType.Unknown) return null
            armTypes.add(armType)
        }
        val type = members.unifyResultTypes(armTypes) ?: return null
        return BloodReceiver.Value(type)
    }

    /**
     * Result type of an `if`/`else` expression: both branches must infer to
     * compatible types; an `if` without `else`, or with unknown/incompatible
     * branches, yields no type.
     */
    private fun inferIfResult(ifNode: PsiElement): BloodReceiver? {
        val items = BloodPsiNav.significantChildren(ifNode)
        val thenIdx = ifThenBranchIndex(items)
        if (thenIdx < 0) return null
        val thenType = inferBlockResult(items[thenIdx])?.asValueType() ?: return null
        var elseIdx = -1
        for (i in thenIdx + 1 until items.size) {
            val el = items[i]
            if (el.node.elementType === T.KEYWORD && el.text == "else") {
                elseIdx = i
                break
            }
        }
        if (elseIdx < 0 || elseIdx + 1 >= items.size) return null
        val elseType = when (items[elseIdx + 1].node.elementType) {
            T.IF_EXPR, T.BLOCK -> inferAt(items, elseIdx + 1, ifNode)?.asValueType()
            else -> inferAt(items, items.size - 1, ifNode)?.asValueType()
        } ?: return null
        val unified = members.unifyResultTypes(listOf(thenType, elseType)) ?: return null
        return BloodReceiver.Value(unified)
    }

    /**
     * Index of the `if` then-branch block: the last direct `BLOCK` before any
     * `else` (so a `try { ... }` block inside the condition is not mistaken for
     * the branch).
     */
    private fun ifThenBranchIndex(items: List<PsiElement>): Int {
        var elseIdx = -1
        for (i in items.indices) {
            val el = items[i]
            if (el.node.elementType === T.KEYWORD && el.text == "else") {
                elseIdx = i
                break
            }
        }
        val limit = if (elseIdx >= 0) elseIdx else items.size
        var thenIdx = -1
        for (i in 1 until limit) {
            if (items[i].node.elementType === T.BLOCK) thenIdx = i
        }
        return thenIdx
    }

    /** Last expression of a block (`{ ... expr }`), if it is a value expression. */
    private fun inferBlockResult(block: PsiElement): BloodReceiver? {
        val items = BloodPsiNav.significantChildren(block)
        var last = items.size - 1
        while (last >= 0) {
            val t = items[last].node.elementType
            if (t === T.RBRACE || t === T.SEMICOLON) last-- else break
        }
        if (last < 0) return null
        val lastEl = items[last]
        when (lastEl.node.elementType) {
            T.LBRACE, T.LET_DECL -> return null
            T.KEYWORD -> if (lastEl.text == "return" || lastEl.text == "break" || lastEl.text == "continue") return null
            T.CONTEXTUAL_KEYWORD -> if (lastEl.text == "try" || lastEl.text == "fail") return null
            else -> {}
        }
        return inferAt(items, last, block)
    }

    /**
     * Result type of a loop expression from its `break` values: every break
     * that targets this loop must agree on a compatible type. Loops with no
     * break value, or with uninferable/conflicting break values, stay unknown.
     */
    private fun inferLoopBreakResult(loopNode: PsiElement): BloodReceiver? {
        val breaks = ArrayList<PsiElement>()
        collectBreaks(loopNode, loopNode, breaks)
        if (breaks.isEmpty()) return null
        val types = ArrayList<BloodType>()
        for (b in breaks) {
            val receiver = breakValueReceiver(b) ?: return null
            val type = receiver.asValueType() ?: return null
            if (type == BloodType.Unknown) return null
            types.add(type)
        }
        val unified = members.unifyResultTypes(types) ?: return null
        return BloodReceiver.Value(unified)
    }

    private fun collectBreaks(node: PsiElement, root: PsiElement, out: MutableList<PsiElement>) {
        var child = node.firstChild
        while (child != null) {
            val el = child
            val type = el.node?.elementType
            if (el !== root && (type === T.LOOP_EXPR || type === T.FOR_EXPR || type === T.WHILE_EXPR ||
                    type === T.CLOSURE || type === T.FN_DECL || type === T.OP_DECL || type === T.IMPL_DECL)
            ) {
                child = child.nextSibling
                continue
            }
            if (type === T.KEYWORD && el.firstChild == null && el.text == "break") {
                out.add(el)
            } else {
                collectBreaks(el, root, out)
            }
            child = child.nextSibling
        }
    }

    /** The receiver of the value carried by `break expr`; bare `break` carries `()`. */
    private fun breakValueReceiver(breakKeyword: PsiElement): BloodReceiver? {
        val container = breakKeyword.parent ?: return null
        val items = BloodPsiNav.significantChildren(container)
        val idx = items.indexOfFirst { it === breakKeyword }
        if (idx < 0) return null
        if (idx + 1 >= items.size) return BloodReceiver.Value(BloodType.Builtin("()"))
        val next = items[idx + 1]
        val nextType = next.node.elementType
        if (nextType === T.RBRACE || nextType === T.SEMICOLON || nextType === T.COMMA ||
            (nextType === T.KEYWORD && next.text == "else")
        ) {
            return BloodReceiver.Value(BloodType.Builtin("()"))
        }
        var end = idx + 1
        var i = idx + 2
        while (i < items.size) {
            val cur = items[i]
            val t = cur.node.elementType
            if (t === T.RBRACE || t === T.SEMICOLON || (t === T.KEYWORD && cur.text == "else")) break
            if (startsNewStatement(items[i - 1], cur)) break
            end = i
            i++
        }
        return inferAt(items, end, container)
    }

    private fun startsNewStatement(prev: PsiElement, next: PsiElement): Boolean {
        val gapStart = prev.textRange.endOffset
        val gapEnd = next.textRange.startOffset
        if (gapEnd <= gapStart) return false
        val text = prev.containingFile?.text ?: return false
        if (gapEnd > text.length) return false
        var hasNewline = false
        for (i in gapStart until gapEnd) {
            if (text[i] == '\n') {
                hasNewline = true
                break
            }
        }
        if (!hasNewline) return false
        val prevText = prev.text.trim()
        val nextText = next.text.trim()
        val continuationPrev = setOf(
            "+", "-", "*", "/", "%", "&&", "||", "&", "|", "^", "<<", ">>", "==", "!=",
            "<", "<=", ">", ">=", "=", ",", ".", "..", "->", "=>", "(", "[", "{", ":",
        )
        val continuationNext = setOf(
            ".", "+", "*", "/", "%", "&&", "||", "&", "|", "^", "<<", ">>", "==", "!=",
            "<", "<=", ">", ">=", "?", "..",
        )
        if (prevText in continuationPrev) return false
        if (nextText in continuationNext) return false
        return true
    }

    private fun literalType(element: PsiElement, type: IElementType): BloodType {
        val text = element.text
        return when (type) {
            T.INTEGER -> {
                val suffix = listOf("usize", "isize", "u128", "i128", "u16", "u32", "u64", "i16", "i32", "i64", "u8", "i8")
                    .firstOrNull { text.contains(it) && !text.startsWith("0x") }
                    ?: "u64"
                BloodType.Builtin(suffix)
            }
            T.FLOAT -> {
                val suffix = if (text.endsWith("f32")) "f32" else "f64"
                BloodType.Builtin(suffix)
            }
            T.CHAR -> BloodType.Builtin("char")
            T.STRING, T.STRING_LITERAL, T.RAW_STRING, T.BLOCK_STRING, T.C_STRING -> BloodType.Builtin("str")
            T.BYTE_STRING -> BloodType.Array(BloodType.Builtin("u8"), null)
            else -> BloodType.Unknown
        }
    }

    private fun inferParenOrCall(items: List<PsiElement>, index: Int, container: PsiElement): BloodReceiver? {
        val open = matchingOpen(items, index, T.RPAREN, T.LPAREN)
        if (open < 0) return null
        val isCall = open > 0 && isCalleeEnd(items[open - 1])
        if (isCall) {
            val callee = inferAt(items, open - 1, container) ?: return null
            val argTypes = inferArguments(items, open + 1, index, container)
            return applyCall(callee, argTypes)
        }
        // Parenthesised expression or tuple.
        var hasTopLevelComma = false
        var depth = 0
        for (i in open + 1 until index) {
            val t = items[i].node.elementType
            if (t === T.LPAREN || t === T.LBRACKET) depth++
            if (t === T.RPAREN || t === T.RBRACKET) if (depth > 0) depth--
            if (t === T.COMMA && depth == 0) {
                hasTopLevelComma = true
                break
            }
        }
        if (!hasTopLevelComma) {
            if (open + 1 >= index) return BloodReceiver.Value(BloodType.Builtin("()"))
            return inferAt(items, index - 1, container)
        }
        val argTypes = inferArguments(items, open + 1, index, container)
        return BloodReceiver.Value(BloodType.Tuple(argTypes))
    }

    private fun inferBracket(items: List<PsiElement>, index: Int, container: PsiElement): BloodReceiver? {
        val open = matchingOpen(items, index, T.RBRACKET, T.LBRACKET)
        if (open < 0) return null
        val isIndex = open > 0 && isCalleeEnd(items[open - 1])
        if (isIndex) {
            val base = inferAt(items, open - 1, container) ?: return null
            val baseType = base.asValueType() ?: return null
            val elem = elementTypeOf(baseType) ?: return null
            return BloodReceiver.Value(elem)
        }
        // Array / vector literal.
        val argTypes = inferArguments(items, open + 1, index, container)
        val elem = argTypes.firstOrNull() ?: BloodType.Unknown
        return BloodReceiver.Value(BloodType.Builtin("Vec", listOf(elem)))
    }

    private fun matchingOpen(
        items: List<PsiElement>,
        closeIndex: Int,
        closeType: IElementType,
        openType: IElementType,
    ): Int {
        var depth = 0
        var i = closeIndex
        while (i >= 0) {
            val type = items[i].node.elementType
            if (type === closeType) depth++
            if (type === openType) {
                depth--
                if (depth == 0) return i
            }
            i--
        }
        return -1
    }

    private fun isCalleeEnd(element: PsiElement): Boolean {
        val type = element.node.elementType
        if (type === T.REFERENCE_EXPR || type === T.RPAREN || type === T.RBRACKET) return true
        if (type === T.KEYWORD) return element.text in setOf("self", "Self", "true", "false")
        return false
    }

    private fun inferArguments(
        items: List<PsiElement>,
        start: Int,
        endExclusive: Int,
        container: PsiElement,
    ): List<BloodType> {
        val result = ArrayList<BloodType>()
        val parts = splitTopLevel(items, start, endExclusive)
        for ((partStart, partEnd) in parts) {
            if (partEnd <= partStart) continue
            var last = partEnd - 1
            // A named argument `label = expr` has the expression after the `=`;
            // trailing `=`-less labels (none in valid code) are ignored.
            val receiver = inferAt(items, last, container)
            result.add(receiver?.asValueType() ?: BloodType.Unknown)
        }
        return result
    }

    private fun splitTopLevel(items: List<PsiElement>, start: Int, endExclusive: Int): List<Pair<Int, Int>> {
        val result = ArrayList<Pair<Int, Int>>()
        var paren = 0
        var bracket = 0
        var angle = 0
        var partStart = start
        var i = start
        while (i < endExclusive) {
            val type = items[i].node.elementType
            when (type) {
                T.LPAREN -> paren++
                T.RPAREN -> if (paren > 0) paren--
                T.LBRACKET -> bracket++
                T.RBRACKET -> if (bracket > 0) bracket--
                T.LT -> angle++
                T.GT -> if (angle > 0) angle--
                T.SHR -> angle = (angle - 2).coerceAtLeast(0)
                T.COMMA -> {
                    if (paren == 0 && bracket == 0 && angle == 0) {
                        result.add(partStart to i)
                        partStart = i + 1
                    }
                }
                else -> {}
            }
            i++
        }
        result.add(partStart to endExclusive)
        return result
    }

    // ------------------------------------------------------------------
    // Struct literals
    // ------------------------------------------------------------------

    private fun inferStructLiteralSuffix(
        items: List<PsiElement>,
        index: Int,
        container: PsiElement,
        literal: PsiElement,
    ): BloodReceiver? {
        if (index <= 0) return null
        val prefix = inferAt(items, index - 1, container) ?: return null
        val fieldTypes = inferStructLiteralFields(literal)
        return when (prefix) {
            is BloodReceiver.TypeQualifier -> when (val type = prefix.type) {
                is BloodType.Resolved -> {
                    val decl = type.decl
                    val genericNames = BloodTypeSyntax.typeParamNamesOf(decl)
                    if (genericNames.isEmpty()) {
                        BloodReceiver.Value(BloodType.Resolved(decl, emptyList()))
                    } else if (type.args.isNotEmpty()) {
                        BloodReceiver.Value(type)
                    } else {
                        val env = HashMap<String, BloodType>()
                        val bindable = genericNames.toSet()
                        for (g in genericNames) env[g] = BloodType.TypeParam(g)
                        val file = decl.containingFile as? BloodFile
                        if (file != null) {
                            val ctx = BloodTypeContext(file, session.snapshot)
                            val fieldList = BloodPsiNav.directChildrenOfType(decl, T.FIELD_LIST).firstOrNull()
                            if (fieldList != null) {
                                for (field in BloodPsiNav.directChildrenOfType(fieldList, T.FIELD_DECL)) {
                                    val name = BloodMemberNames.nameOf(field) ?: continue
                                    val actual = fieldTypes[name] ?: continue
                                    val declared = members.fieldTypeOfComposite(
                                        field, ctx, decl.textRange.startOffset, env, BloodType.Resolved(decl, emptyList()),
                                    ) ?: continue
                                    BloodTypeUnify.unify(declared, actual, env, bindable)
                                }
                            }
                        }
                        val args = genericNames.map { env[it] ?: BloodType.TypeParam(it) }
                        BloodReceiver.Value(BloodType.Resolved(decl, args))
                    }
                }
                is BloodType.Builtin -> BloodReceiver.Value(type)
                else -> BloodReceiver.Value(type)
            }
            is BloodReceiver.Constructor -> BloodReceiver.Value(prefix.info.constructedTypeWithFields(fieldTypes))
            is BloodReceiver.Value -> BloodReceiver.Value(prefix.type)
            else -> null
        }
    }

    private fun inferStructLiteralFields(literal: PsiElement): Map<String, BloodType> {
        val items = BloodPsiNav.significantChildren(literal)
        val result = LinkedHashMap<String, BloodType>()
        var i = 0
        while (i < items.size) {
            val el = items[i]
            val type = el.node.elementType
            if (type === T.LBRACE || type === T.RBRACE || type === T.COMMA) {
                i++
                continue
            }
            if (type === T.IDENTIFIER && el.firstChild == null && i + 1 < items.size && items[i + 1].node.elementType === T.COLON) {
                val label = T.semanticName(el.text)
                val valueStart = i + 2
                val valueEnd = findEntryEnd(items, valueStart)
                if (valueEnd > valueStart) {
                    val receiver = inferAt(items, valueEnd - 1, literal)
                    receiver?.asValueType()?.let { result[label] = it }
                }
                i = valueEnd
                if (i < items.size && items[i].node.elementType === T.COMMA) i++
                continue
            }
            if (type === T.REFERENCE_EXPR && el is BloodReferenceExprImpl) {
                val label = T.semanticName(el.text)
                val receiver = inferAt(items, i, literal)
                receiver?.asValueType()?.let { result[label] = it }
                i++
                if (i < items.size && items[i].node.elementType === T.COMMA) i++
                continue
            }
            if (type === T.DOTDOT) {
                i = findEntryEnd(items, i + 1)
                if (i < items.size && items[i].node.elementType === T.COMMA) i++
                continue
            }
            i++
        }
        return result
    }

    private fun findEntryEnd(items: List<PsiElement>, start: Int): Int {
        var paren = 0
        var bracket = 0
        var i = start
        while (i < items.size) {
            val type = items[i].node.elementType
            when (type) {
                T.LPAREN -> paren++
                T.RPAREN -> if (paren > 0) paren--
                T.LBRACKET -> bracket++
                T.RBRACKET -> if (bracket > 0) bracket--
                T.COMMA -> if (paren == 0 && bracket == 0) return i
                T.RBRACE -> if (paren == 0 && bracket == 0) return i
                else -> {}
            }
            i++
        }
        return i
    }

    // ------------------------------------------------------------------
    // Reference chains and member steps
    // ------------------------------------------------------------------

    private fun inferReferenceAt(
        items: List<PsiElement>,
        index: Int,
        container: PsiElement,
        reference: BloodReferenceExprImpl,
    ): BloodReceiver? {
        if (refCache.containsKey(reference)) return refCache[reference]
        if (!refVisiting.add(reference)) return null
        try {
            val result = computeReferenceReceiver(items, index, container)
            refCache[reference] = result
            return result
        } finally {
            refVisiting.remove(reference)
        }
    }

    private fun computeReferenceReceiver(
        items: List<PsiElement>,
        index: Int,
        container: PsiElement,
    ): BloodReceiver? {
        // Collect the contiguous dotted reference chain ending at index.
        val chain = ArrayList<Pair<Int, BloodReferenceExprImpl>>()
        var curIdx = index
        val firstElement = items.getOrNull(curIdx) as? BloodReferenceExprImpl ?: return null
        chain.add(curIdx to firstElement)
        while (curIdx - 2 >= 0 &&
            items[curIdx - 1].node.elementType === T.DOT &&
            items[curIdx - 2].node.elementType === T.REFERENCE_EXPR
        ) {
            curIdx -= 2
            val ref = items[curIdx] as? BloodReferenceExprImpl ?: break
            chain.add(curIdx to ref)
        }
        chain.reverse() // left to right
        val firstIdx = chain[0].first

        // Postfix member chain on an arbitrary receiver expression: `make().x`,
        // `(p).x`, `self.x`, `"s".len`, `p.scale(2).x`; or a leading-dot
        // variant expression (`.Some(x)`, `.Open`, `.Rect { ... }`).
        if (firstIdx >= 1 && items[firstIdx - 1].node.elementType === T.DOT) {
            val before = if (firstIdx >= 2) items[firstIdx - 2] else null
            if (before != null && canEndExpression(before)) {
                val receiver = inferAt(items, firstIdx - 2, container) ?: return null
                return threadMembers(receiver, chain, 0, items)
            }
            val variant = resolveLeadingDotVariant(chain[0].second) ?: return null
            val receiver = variant.receiver ?: return null
            return threadMembers(receiver, chain, 1, items)
        }

        val firstRef = chain[0].second
        val firstName = T.semanticName(firstRef.text)
        val firstOffset = firstRef.textRange.startOffset

        // 1. Lexical binding (shadows top-level names exactly like the resolver).
        val local = session.model.resolveLocal(firstName, firstOffset)
        if (local != null) {
            val receiver = receiverForLocal(local.element)
            return threadMembers(receiver, chain, 1, items)
        }

        // 2. Same-namespace top-level declaration.
        val top = BloodLookup.sameNamespaceLookup(firstName, firstOffset, session.file, session.model, session.snapshot)
        if (top != null) {
            val receiver = receiverForTopLevel(top)
            return threadMembers(receiver, chain, 1, items)
        }

        // 3. Qualified path whose longest prefix names a top-level declaration.
        for (k in chain.size - 1 downTo 1) {
            val qualified = (0..k).joinToString(".") { T.semanticName(chain[it].second.text) }
            val candidates = BloodLookup.topLevelByQualified(qualified, session.file, session.model, session.snapshot)
                .filter { it.ownerSegments.isEmpty() }
            val decl = BloodLookup.pickQualified(candidates, session.file) ?: continue
            val receiver = receiverForTopLevel(decl)
            return threadMembers(receiver, chain, k + 1, items)
        }

        // 4. Prelude / std builtin type qualifiers (`Vec.new()`, `std.bytes.Bytes.new()`).
        if (firstName == "std") {
            for (k in chain.size - 1 downTo 1) {
                val seg = T.semanticName(chain[k].second.text)
                if (seg in BUILTIN_TYPE_NAMES) {
                    val receiver = BloodReceiver.TypeQualifier(BloodType.Builtin(seg))
                    return threadMembers(receiver, chain, k + 1, items)
                }
            }
        }
        if (firstName in BUILTIN_TYPE_NAMES) {
            val receiver = BloodReceiver.TypeQualifier(BloodType.Builtin(firstName))
            return threadMembers(receiver, chain, 1, items)
        }
        return null
    }

    private fun threadMembers(
        start: BloodReceiver,
        chain: List<Pair<Int, BloodReferenceExprImpl>>,
        from: Int,
        items: List<PsiElement>,
    ): BloodReceiver? {
        var current: BloodReceiver? = start
        for (i in from until chain.size) {
            val (segIndex, ref) = chain[i]
            val memberName = T.semanticName(ref.text)
            val isCall = items.getOrNull(segIndex + 1)?.node?.elementType === T.LPAREN
            current = current?.let { receiver ->
                members.resolveMember(receiver, memberName, session.file, session.model, isCall)?.receiver
            }
            if (current == null) return null
        }
        return current
    }

    // ------------------------------------------------------------------
    // Expected types and leading-dot enum variants
    // ------------------------------------------------------------------

    /**
     * Resolves a leading-dot variant reference (`.Some(v)`, `.Open`,
     * `.Rect { ... }`) against the expected/scrutinee type at its position.
     * Ambiguous expected types or conflicting candidate resolutions return
     * `null` rather than guessing.
     */
    fun resolveLeadingDotVariant(ref: BloodReferenceExprImpl): BloodMemberResolution? {
        if (!isLeadingDotReference(ref)) return null
        val expected = inferExpectedTypesAt(ref)
        if (expected.isEmpty()) return null
        val name = T.semanticName(ref.text)
        val hits = ArrayList<BloodMemberResolution>()
        for (type in expected) {
            val hit = members.resolveVariantOnType(type, name) ?: continue
            hits.add(hit)
        }
        if (hits.isEmpty()) return null
        val first = hits[0]
        if (hits.all { sameVariantResolution(it, first) }) return first
        return null
    }

    private fun sameVariantResolution(a: BloodMemberResolution, b: BloodMemberResolution): Boolean {
        if (a.target !== b.target) return false
        val at = a.receiver?.asValueType()?.displayName()
        val bt = b.receiver?.asValueType()?.displayName()
        return at == bt
    }

    /** Candidate expected/scrutinee types at [element], deduplicated and conservative. */
    fun inferExpectedTypesAt(element: PsiElement): List<BloodType> {
        if (!expectedVisiting.add(element)) return emptyList()
        try {
            val result = computeExpectedTypes(element)
            val dedup = LinkedHashMap<String, BloodType>()
            for (t in result) {
                if (t == BloodType.Unknown) continue
                dedup.putIfAbsent(t.displayName(), t)
            }
            return dedup.values.toList()
        } finally {
            expectedVisiting.remove(element)
        }
    }

    private fun computeExpectedTypes(element: PsiElement): List<BloodType> {
        val parent = element.parent ?: return emptyList()
        val parentType = parent.node?.elementType
        // Pattern positions use the scrutinee / matched expression type.
        when (parentType) {
            T.MATCH_ARM -> {
                if (isBeforeFatArrow(parent, element)) {
                    return listOfNotNull(matchScrutineeType(parent))
                }
            }
            T.CATCH_ARM -> {
                if (isBeforeFatArrow(parent, element)) {
                    val catchExpr = ancestorOfType(parent, T.CATCH_EXPR) ?: return emptyList()
                    return tryFailureTypesForCatch(catchExpr)
                }
            }
            T.IF_EXPR, T.WHILE_EXPR -> {
                val items = BloodPsiNav.significantChildren(parent)
                val idx = directChildIndex(parent, element)
                if (idx >= 0) {
                    val branchIdx = ifThenBranchIndex(items)
                    var isIdx = -1
                    for (i in idx - 1 downTo 0) {
                        val el = items[i]
                        if (el.node.elementType === T.CONTEXTUAL_KEYWORD && el.text == "is") {
                            isIdx = i
                            break
                        }
                        if (el.node.elementType === T.KEYWORD && (el.text == "if" || el.text == "while")) break
                        if (el.node.elementType === T.BLOCK) break
                    }
                    if (isIdx > 0 && idx > isIdx && (branchIdx < 0 || idx < branchIdx)) {
                        return listOfNotNull(inferAt(items, isIdx - 1, parent)?.asValueType())
                    }
                }
            }
            T.LET_DECL -> {
                val items = BloodPsiNav.significantChildren(parent)
                val idx = directChildIndex(parent, element)
                val eq = findTopLevel(items, T.EQ, 0, items.size)
                if (idx >= 0 && eq >= 0 && idx < eq) {
                    return listOfNotNull(letRhsType(parent))
                }
            }
            T.PARAM -> {
                val items = BloodPsiNav.significantChildren(parent)
                val idx = directChildIndex(parent, element)
                val colon = topLevelColon(items)
                if (idx >= 0 && colon >= 0 && idx < colon) {
                    return listOfNotNull(parseLocalType(items, colon + 1, items.size, parent))
                }
            }
        }

        // Expression contexts, nearest expectation first.
        val dot = BloodPsiNav.prevSignificant(element)
        val beforeDot = if (dot != null && dot.node.elementType === T.DOT) BloodPsiNav.prevSignificant(dot) else null
        if (beforeDot != null) {
            if (beforeDot.node.elementType === T.KEYWORD && beforeDot.text == "return") {
                val callable = enclosingCallable(element) ?: return emptyList()
                return listOfNotNull(callableReturnType(callable))
            }
            if (beforeDot.node.elementType === T.CONTEXTUAL_KEYWORD && beforeDot.text.trim() == "fail") {
                val callable = enclosingCallable(element) ?: return emptyList()
                return callableFailsTypes(callable)
            }
        }
        expectedCallArgumentType(element)?.let { return listOf(it) }
        structLiteralFieldExpected(element)?.let { return listOf(it) }
        expectedFromLetInitializer(element)?.let { return listOf(it) }
        // Field default value (`field: T = .Open`).
        var ancestor: PsiElement? = parent
        while (ancestor != null && ancestor !is PsiFile) {
            val kind = ancestor.node?.elementType
            if (kind === T.FIELD_DECL) {
                val file = ancestor.containingFile as? BloodFile
                if (file != null) {
                    val ctx = BloodTypeContext(file, session.snapshot)
                    val fieldType = members.fieldTypeOfComposite(
                        ancestor, ctx, ancestor.textRange.startOffset,
                        BloodTypeSyntax.typeParamsInScope(ancestor), null,
                    )
                    if (fieldType != null) return listOf(fieldType)
                }
                break
            }
            if (kind === T.BLOCK || kind === T.LET_DECL) break
            ancestor = ancestor.parent
        }
        // Assignment to a typed place (`s = .Open`).
        if (beforeDot != null && beforeDot.node.elementType === T.EQ && parentType !== T.LET_DECL) {
            val items = BloodPsiNav.significantChildren(parent)
            val eqIdx = items.indexOfFirst { it === beforeDot }
            if (eqIdx > 0) {
                val lhsType = inferAt(items, eqIdx - 1, parent)?.asValueType()
                if (lhsType != null && lhsType != BloodType.Unknown) return listOf(lhsType)
            }
        }
        // Tail expression of a callable body (`fn f() -> Shape { .Open }`).
        if (parentType === T.BLOCK && dot != null) {
            val items = BloodPsiNav.significantChildren(parent)
            val dotIdx = items.indexOfFirst { it === dot }
            if (dotIdx >= 0 && isTailLeadingDot(items, dotIdx)) {
                val callable = enclosingCallable(parent)
                if (callable != null && parent.parent === callable) {
                    return listOfNotNull(callableReturnType(callable))
                }
            }
        }
        // Branch of an `if`/`else` that itself sits in an expected position.
        if (parentType === T.BLOCK) {
            val ifNode = parent.parent
            if (ifNode != null && ifNode.node?.elementType === T.IF_EXPR && dot != null) {
                val items = BloodPsiNav.significantChildren(parent)
                val dotIdx = items.indexOfFirst { it === dot }
                if (dotIdx >= 0 && isTailLeadingDot(items, dotIdx)) {
                    val expected = expectedForCompositeExpression(ifNode)
                    if (expected.isNotEmpty()) return expected
                }
            }
        }
        return emptyList()
    }

    /** Expected types for a composite expression item (an `if` expression used as a value). */
    private fun expectedForCompositeExpression(expr: PsiElement): List<BloodType> {
        val parent = expr.parent ?: return emptyList()
        val items = BloodPsiNav.significantChildren(parent)
        val idx = items.indexOfFirst { it === expr }
        if (idx < 0) return emptyList()
        // Direct `return expr` / `fail expr`.
        val before = if (idx > 0) items[idx - 1] else null
        if (before != null) {
            if (before.node.elementType === T.KEYWORD && before.text == "return") {
                val callable = enclosingCallable(expr) ?: return emptyList()
                return listOfNotNull(callableReturnType(callable))
            }
            if (before.node.elementType === T.CONTEXTUAL_KEYWORD && before.text.trim() == "fail") {
                val callable = enclosingCallable(expr) ?: return emptyList()
                return callableFailsTypes(callable)
            }
        }
        expectedCallArgumentTypeForPosition(parent, items, idx, expr)?.let { return listOf(it) }
        structLiteralFieldExpectedAt(items, idx, parent)?.let { return listOf(it) }
        expectedFromLetInitializer(expr)?.let { return listOf(it) }
        if (parent.node?.elementType === T.BLOCK) {
            val last = lastContentIndex(items)
            if (idx == last) {
                val callable = enclosingCallable(parent)
                if (callable != null && parent.parent === callable) {
                    return listOfNotNull(callableReturnType(callable))
                }
                if (parent.parent != null && parent.parent.node?.elementType === T.IF_EXPR) {
                    return expectedForCompositeExpression(parent.parent)
                }
            }
        }
        if (parent.node?.elementType === T.IF_EXPR) {
            // `if c { x } else { if d { .Open } else { ... } }` nested branch.
            val ifParent = parent
            return expectedForCompositeExpression(ifParent)
        }
        return emptyList()
    }

    private fun canEndExpression(element: PsiElement): Boolean {
        val type = element.node.elementType
        return when (type) {
            T.REFERENCE_EXPR, T.RPAREN, T.RBRACKET -> true
            T.STRUCT_LITERAL, T.STRING_LITERAL, T.IF_EXPR, T.MATCH_EXPR, T.LOOP_EXPR, T.FOR_EXPR,
            T.WHILE_EXPR, T.BLOCK, T.CLOSURE -> true
            T.KEYWORD -> element.text in setOf("self", "Self", "true", "false")
            T.INTEGER, T.FLOAT, T.CHAR, T.STRING, T.RAW_STRING, T.BLOCK_STRING, T.BYTE_STRING, T.C_STRING -> true
            else -> false
        }
    }

    private fun isLeadingDotReference(ref: BloodReferenceExprImpl): Boolean {
        val dot = BloodPsiNav.prevSignificant(ref) ?: return false
        if (dot.node.elementType !== T.DOT) return false
        val before = BloodPsiNav.prevSignificant(dot)
        return before == null || !canEndExpression(before)
    }

    private fun directChildIndex(container: PsiElement, element: PsiElement): Int {
        var anchor: PsiElement? = element
        while (anchor != null && anchor.parent !== container) anchor = anchor.parent
        if (anchor == null) return -1
        return BloodPsiNav.significantChildren(container).indexOfFirst { it === anchor }
    }

    private fun isBeforeFatArrow(container: PsiElement, element: PsiElement): Boolean {
        val items = BloodPsiNav.significantChildren(container)
        val idx = directChildIndex(container, element)
        if (idx < 0) return false
        var arrow = -1
        for (i in items.indices) {
            if (items[i].node.elementType === T.FAT_ARROW) {
                arrow = i
                break
            }
        }
        return arrow < 0 || idx < arrow
    }

    private fun topLevelColon(items: List<PsiElement>): Int {
        var paren = 0
        var brace = 0
        var bracket = 0
        for (i in items.indices) {
            val t = items[i].node.elementType
            when (t) {
                T.LPAREN -> paren++
                T.RPAREN -> if (paren > 0) paren--
                T.LBRACE -> brace++
                T.RBRACE -> if (brace > 0) brace--
                T.LBRACKET -> bracket++
                T.RBRACKET -> if (bracket > 0) bracket--
                T.COLON -> if (paren == 0 && brace == 0 && bracket == 0) return i
                else -> {}
            }
        }
        return -1
    }

    private fun matchScrutineeType(arm: PsiElement): BloodType? {
        val matchNode = ancestorOfType(arm, T.MATCH_EXPR) ?: return null
        val matchItems = BloodPsiNav.significantChildren(matchNode)
        var armListBrace = -1
        for (i in matchItems.indices) {
            if (matchItems[i].node.elementType === T.LBRACE) {
                armListBrace = i
                break
            }
        }
        if (armListBrace <= 0) return null
        return inferAt(matchItems, armListBrace - 1, matchNode)?.asValueType()
    }

    private fun letRhsType(letNode: PsiElement): BloodType? {
        val items = BloodPsiNav.significantChildren(letNode)
        val eq = findTopLevel(items, T.EQ, 0, items.size)
        if (eq < 0 || eq + 1 >= items.size) return null
        var rhsEnd = items.size
        for (i in eq + 1 until items.size) {
            val el = items[i]
            if (el.node.elementType === T.KEYWORD && el.text == "else") {
                rhsEnd = i
                break
            }
            if (el.node.elementType === T.SEMICOLON) {
                rhsEnd = i
                break
            }
        }
        if (rhsEnd - 1 <= eq) return null
        return inferAt(items, rhsEnd - 1, letNode)?.asValueType()
    }

    private fun expectedFromLetInitializer(element: PsiElement): BloodType? {
        var current: PsiElement? = element.parent
        while (current != null && current !is PsiFile) {
            if (current.node?.elementType === T.LET_DECL) {
                val items = BloodPsiNav.significantChildren(current)
                val anchorIdx = directChildIndex(current, element)
                val eq = findTopLevel(items, T.EQ, 0, items.size)
                if (anchorIdx >= 0 && eq >= 0 && anchorIdx > eq) {
                    // Simple binder annotation `let x: T = ...`.
                    if (items.size > 3 && items[2].node.elementType === T.COLON && eq > 3) {
                        return parseLocalType(items, 3, eq, current)
                    }
                }
                return null
            }
            if (current.node?.elementType === T.FN_DECL || current.node?.elementType === T.OP_DECL) return null
            current = current.parent
        }
        return null
    }

    private fun expectedCallArgumentType(element: PsiElement): BloodType? {
        val parent = element.parent ?: return null
        val items = BloodPsiNav.significantChildren(parent)
        val idx = items.indexOfFirst { it === element }
        if (idx < 0) return null
        return expectedCallArgumentTypeForPosition(parent, items, idx, element)
    }

    private fun expectedCallArgumentTypeForPosition(
        container: PsiElement,
        items: List<PsiElement>,
        targetIdx: Int,
        anchor: PsiElement,
    ): BloodType? {
        // Opening parentheses enclosing the position (before the leading dot of
        // a variant reference, or the composite expression itself).
        var scanEnd = targetIdx
        if (anchor.node?.elementType === T.REFERENCE_EXPR) {
            val prev = BloodPsiNav.prevSignificant(anchor)
            if (prev != null && prev.node.elementType === T.DOT) scanEnd = targetIdx - 1
        }
        val stack = ArrayList<Int>()
        for (i in 0 until scanEnd) {
            val t = items[i].node.elementType
            if (t === T.LPAREN) {
                stack.add(i)
            } else if (t === T.RPAREN) {
                if (stack.isNotEmpty()) stack.removeAt(stack.size - 1)
            }
        }
        for (k in stack.indices.reversed()) {
            val open = stack[k]
            if (open <= 0 || !isCalleeEnd(items[open - 1])) continue
            val callee = inferAt(items, open - 1, container) ?: return null
            var depth = 0
            var argIndex = 0
            for (i in open + 1 until scanEnd) {
                val t = items[i].node.elementType
                when (t) {
                    T.LPAREN, T.LBRACKET -> depth++
                    T.RPAREN, T.RBRACKET -> if (depth > 0) depth--
                    T.COMMA -> if (depth == 0) argIndex++
                    else -> {}
                }
            }
            return members.expectedArgumentType(callee, argIndex)
        }
        return null
    }

    private fun structLiteralFieldExpected(element: PsiElement): BloodType? {
        val parent = element.parent ?: return null
        if (parent.node?.elementType !== T.STRUCT_LITERAL) return null
        val items = BloodPsiNav.significantChildren(parent)
        val idx = items.indexOfFirst { it === element }
        if (idx < 0) return null
        return structLiteralFieldExpectedAt(items, idx, parent)
    }

    private fun structLiteralFieldExpectedAt(
        items: List<PsiElement>,
        targetIdx: Int,
        literal: PsiElement,
    ): BloodType? {
        if (literal.node?.elementType !== T.STRUCT_LITERAL) return null
        // Field label immediately before the value expression.
        var colon = -1
        var i = targetIdx - 1
        if (i >= 0 && items[i].node.elementType === T.DOT) i--
        while (i >= 0) {
            val t = items[i].node.elementType
            if (t === T.COMMA || t === T.LBRACE || t === T.RBRACE) break
            if (t === T.COLON) {
                colon = i
                break
            }
            i--
        }
        if (colon <= 0) return null
        val labelEl = items[colon - 1]
        val type = labelEl.node.elementType
        val label = when {
            type === T.IDENTIFIER && labelEl.firstChild == null -> T.semanticName(labelEl.text)
            type === T.REFERENCE_EXPR || type === T.NAME -> T.semanticName(labelEl.text.trim())
            else -> null
        } ?: return null
        val parent = literal.parent ?: return null
        val parentItems = BloodPsiNav.significantChildren(parent)
        val litIdx = parentItems.indexOfFirst { it === literal }
        if (litIdx <= 0) return null
        val prefix = inferAt(parentItems, litIdx - 1, parent) ?: return null
        return when (prefix) {
            is BloodReceiver.TypeQualifier -> {
                when (val type2 = prefix.type) {
                    is BloodType.Resolved -> {
                        members.resolveMember(
                            BloodReceiver.Value(type2), label, session.file, session.model, false,
                        )?.receiver?.asValueType()
                    }
                    else -> null
                }
            }
            is BloodReceiver.Constructor -> prefix.info.namedFieldTypes[label]
            else -> null
        }
    }

    private fun leadingDotExpressionEnd(items: List<PsiElement>, dotIdx: Int): Int {
        var i = dotIdx
        if (i + 1 < items.size && items[i + 1].node.elementType === T.REFERENCE_EXPR) i++
        var guard = 0
        while (i + 1 < items.size && guard++ < 1024) {
            val next = items[i + 1]
            when (next.node.elementType) {
                T.LPAREN -> {
                    val close = matchingClose(items, i + 1, T.LPAREN, T.RPAREN)
                    if (close < 0) return i
                    i = close
                }
                T.LBRACKET -> {
                    val close = matchingClose(items, i + 1, T.LBRACKET, T.RBRACKET)
                    if (close < 0) return i
                    i = close
                }
                T.STRUCT_LITERAL -> i++
                T.DOT -> {
                    if (i + 2 < items.size && items[i + 2].node.elementType === T.REFERENCE_EXPR) i += 2 else return i
                }
                else -> return i
            }
        }
        return i
    }

    private fun matchingClose(items: List<PsiElement>, openIdx: Int, openType: IElementType, closeType: IElementType): Int {
        var depth = 0
        var i = openIdx
        while (i < items.size) {
            val t = items[i].node.elementType
            if (t === openType) depth++
            if (t === closeType) {
                depth--
                if (depth == 0) return i
            }
            i++
        }
        return -1
    }

    private fun lastContentIndex(items: List<PsiElement>): Int {
        var last = items.size - 1
        while (last >= 0 && (items[last].node.elementType === T.RBRACE || items[last].node.elementType === T.SEMICOLON)) last--
        return last
    }

    private fun isTailLeadingDot(items: List<PsiElement>, dotIdx: Int): Boolean {
        return leadingDotExpressionEnd(items, dotIdx) == lastContentIndex(items)
    }

    private fun enclosingCallable(element: PsiElement): PsiElement? {
        var current: PsiElement? = element.parent
        while (current != null && current !is PsiFile) {
            val kind = current.node?.elementType
            if (kind === T.FN_DECL || kind === T.OP_DECL) return current
            current = current.parent
        }
        return null
    }

    private fun callableOwnerType(decl: PsiElement): BloodType? {
        return when (decl.node?.elementType) {
            T.FN_DECL -> (decl as? BloodNamedElementImpl)?.takeIf { it.isCompanion }?.let { companionOwnerType(it) }
            T.OP_DECL -> ownerTypeOfOp(decl)
            else -> null
        }
    }

    private fun callableReturnType(decl: PsiElement): BloodType? {
        val file = decl.containingFile as? BloodFile ?: return null
        val ctx = BloodTypeContext(file, session.snapshot)
        val env = BloodTypeSyntax.typeParamsInScope(decl)
        val owner = callableOwnerType(decl)
        return members.returnTypeOf(decl, ctx, env, owner)
    }

    private fun callableFailsTypes(decl: PsiElement): List<BloodType> {
        val file = decl.containingFile as? BloodFile ?: return emptyList()
        return members.failsTypesOf(decl, file, emptyMap(), callableOwnerType(decl))
    }

    private fun ancestorOfType(element: PsiElement, type: IElementType): PsiElement? {
        var current: PsiElement? = element.parent
        while (current != null && current !is PsiFile) {
            if (current.node?.elementType === type) return current
            current = current.parent
        }
        return null
    }

    // ------------------------------------------------------------------
    // Catch failure types
    // ------------------------------------------------------------------

    private fun tryFailureTypesForCatch(catchExpr: PsiElement): List<BloodType> {
        catchFailureCache[catchExpr]?.let { return it }
        // Reserve an empty entry first to break any recursive inference cycle.
        catchFailureCache[catchExpr] = emptyList()
        val result = ArrayList<BloodType>()
        val parent = catchExpr.parent
        if (parent != null) {
            val items = BloodPsiNav.significantChildren(parent)
            val catchIdx = items.indexOfFirst { it === catchExpr }
            if (catchIdx > 0) {
                var foundTry = -1
                var start = 0
                for (i in catchIdx - 1 downTo 0) {
                    val el = items[i]
                    val t = el.node.elementType
                    if (t === T.CONTEXTUAL_KEYWORD && el.text.trim() == "try") {
                        foundTry = i
                        break
                    }
                    if (t === T.EQ || t === T.SEMICOLON || t === T.COMMA || t === T.LBRACE ||
                        t === T.RBRACE || t === T.LET_DECL || t === T.CONTEXTUAL_KEYWORD ||
                        (t === T.KEYWORD && (el.text == "let" || el.text == "return" || el.text == "if" ||
                            el.text == "while" || el.text == "match" || el.text == "else"))
                    ) {
                        start = i + 1
                        break
                    }
                    if (i < catchIdx - 1 && startsNewStatement(items[i], items[i + 1])) {
                        start = i + 1
                        break
                    }
                }
                val regionStart = if (foundTry >= 0) foundTry + 1 else start
                if (regionStart < catchIdx) {
                    val region = items.subList(regionStart, catchIdx)
                    collectFailuresFromRegion(region, parent, catchExpr, result)
                }
            }
        }
        val dedup = LinkedHashMap<String, BloodType>()
        for (t in result) dedup.putIfAbsent(t.displayName(), t)
        val finalList = dedup.values.toList()
        catchFailureCache[catchExpr] = finalList
        return finalList
    }

    private fun collectFailuresFromRegion(
        region: List<PsiElement>,
        container: PsiElement,
        catchExpr: PsiElement,
        out: MutableList<BloodType>,
    ) {
        val callRefs = ArrayList<BloodReferenceExprImpl>()
        for (element in region) {
            collectCallReferences(element, catchExpr, callRefs)
        }
        for (ref in callRefs) {
            collectFailureTypesForCall(ref, catchExpr, out)
        }
    }

    private fun collectCallReferences(
        element: PsiElement,
        stopAt: PsiElement,
        out: MutableList<BloodReferenceExprImpl>,
    ) {
        if (element === stopAt) return
        val kind = element.node?.elementType
        if (kind === T.CATCH_EXPR || kind === T.CLOSURE || kind === T.FN_DECL || kind === T.OP_DECL) return
        if (element is BloodReferenceExprImpl && callParensForRef(element) != null) {
            out.add(element)
        }
        var child = element.firstChild
        while (child != null) {
            collectCallReferences(child, stopAt, out)
            child = child.nextSibling
        }
    }

    /** The `(`/`)` pair of a call whose callee is [ref], or `null` if not a call. */
    private fun callParensForRef(ref: BloodReferenceExprImpl): Pair<PsiElement, PsiElement>? {
        val parent = ref.parent ?: return null
        val items = BloodPsiNav.significantChildren(parent)
        val idx = items.indexOfFirst { it === ref }
        if (idx < 0) return null
        var nextIdx = idx + 1
        if (nextIdx >= items.size) return null
        // Generic call: callee `<...>` `(`.
        if (items[nextIdx].node.elementType === T.LT) {
            var depth = 0
            var i = nextIdx
            while (i < items.size) {
                val t = items[i].node.elementType
                if (t === T.LT) depth++
                if (t === T.GT) depth--
                if (t === T.SHR) depth -= 2
                if (depth <= 0) {
                    nextIdx = i + 1
                    break
                }
                i++
            }
            if (nextIdx >= items.size) return null
        }
        if (items[nextIdx].node.elementType !== T.LPAREN) return null
        val open = items[nextIdx]
        var depth = 0
        var close: PsiElement? = null
        var i = nextIdx
        while (i < items.size) {
            val t = items[i].node.elementType
            if (t === T.LPAREN) depth++
            if (t === T.RPAREN) {
                depth--
                if (depth == 0) {
                    close = items[i]
                    break
                }
            }
            i++
        }
        val closeEl = close ?: return null
        return open to closeEl
    }

    private fun collectFailureTypesForCall(
        ref: BloodReferenceExprImpl,
        catchExpr: PsiElement,
        out: MutableList<BloodType>,
    ) {
        val receiver = inferReferenceReceiver(ref) ?: return
        if (receiver !is BloodReceiver.FunctionValue) return
        val callable = receiver.callable
        val fails = members.failsTypesOf(
            callable.declaration, callable.file, callable.fixedEnv, callable.ownerType,
        )
        out.addAll(fails)
        val parens = callParensForRef(ref) ?: return
        val hasQuestion = BloodPsiNav.nextSignificant(parens.second)?.node?.elementType === T.QUESTION
        val finalCall = isFinalCallOfTryRegion(ref, parens.second, catchExpr)
        if (hasQuestion || finalCall) {
            val returnType = members.callReturnType(callable, emptyList())
            resultErrorTypes(returnType).forEach { out.add(it) }
        }
    }

    private fun isFinalCallOfTryRegion(
        ref: BloodReferenceExprImpl,
        closeParen: PsiElement,
        catchExpr: PsiElement,
    ): Boolean {
        val parent = ref.parent ?: return false
        val items = BloodPsiNav.significantChildren(parent)
        val closeIdx = items.indexOfFirst { it === closeParen }
        if (closeIdx < 0) return false
        var i = closeIdx + 1
        if (i < items.size && items[i].node.elementType === T.QUESTION) i++
        if (i >= items.size) return true
        val next = items[i]
        val nextType = next.node.elementType
        if (next === catchExpr) return true
        if (nextType === T.RBRACE) {
            // Inside a try block: the call is the block's last expression.
            val kind = parent.node?.elementType
            if (kind === T.BLOCK) return true
        }
        return false
    }

    private fun resultErrorTypes(type: BloodType?): List<BloodType> {
        if (type == null) return emptyList()
        return when (type) {
            is BloodType.Builtin -> {
                if (type.name == "Result" && type.args.size >= 2) listOf(type.args[1]) else emptyList()
            }
            is BloodType.Resolved -> {
                val decl = type.decl
                if (decl.semanticName == "Result" && type.args.size >= 2) listOf(type.args[1]) else emptyList()
            }
            else -> emptyList()
        }
    }

    /**
     * Resolves a named field label (a plain label leaf in a struct literal or
     * struct/variant pattern) to the field declaration on the inferred owner
     * type. Labels are not PSI references in the current parser, so this helper
     * exposes the semantic target for integration; ambiguous/unknown owners
     * return `null`.
     */
    fun resolveFieldLabelTarget(labelElement: PsiElement): PsiElement? {
        // Tolerate a label wrapped in a `NAME` child as well as a bare leaf.
        val anchor = if (labelElement.parent?.node?.elementType === T.NAME) labelElement.parent else labelElement
        val parent = anchor.parent ?: return null
        val label = fieldLabelText(anchor) ?: return null
        if (parent.node?.elementType === T.STRUCT_LITERAL) {
            val literal = parent
            val literalParent = literal.parent ?: return null
            val parentItems = BloodPsiNav.significantChildren(literalParent)
            val litIdx = parentItems.indexOfFirst { it === literal }
            if (litIdx <= 0) return null
            val prefix = inferAt(parentItems, litIdx - 1, literalParent) ?: return null
            return when (prefix) {
                is BloodReceiver.TypeQualifier -> {
                    val type = prefix.type
                    if (type is BloodType.Resolved && type.decl.kind === T.STRUCT_DECL) {
                        members.findFieldNameElement(type.decl, label)
                    } else {
                        null
                    }
                }
                is BloodReceiver.Constructor -> {
                    val info = prefix.info
                    val enumDecl = info.enumDecl
                    if (enumDecl != null) {
                        members.variantFieldNameElement(enumDecl, info.enumType.arguments(), info.variantName, label)
                    } else {
                        null
                    }
                }
                else -> null
            }
        }
        // Pattern field label: resolve through the inferred expected/scrutinee type.
        val expected = inferExpectedTypesAt(anchor)
        if (expected.isEmpty()) return null
        val parentItems = BloodPsiNav.significantChildren(parent)
        val labelIdx = parentItems.indexOfFirst { it === anchor }
        if (labelIdx < 0) return null
        var variantName: String? = null
        for (i in 0 until labelIdx) {
            val el = parentItems[i]
            if (el.node.elementType === T.REFERENCE_EXPR) variantName = T.semanticName(el.text)
        }
        val targets = ArrayList<PsiElement>()
        for (type in expected) {
            val normalized = members.normalizeAliasType(type)
            if (normalized !is BloodType.Resolved) continue
            val decl = normalized.decl
            val target = when (decl.kind) {
                T.STRUCT_DECL -> members.findFieldNameElement(decl, label)
                T.ENUM_DECL -> variantName?.let {
                    members.variantFieldNameElement(decl, normalized.args, it, label)
                }
                else -> null
            } ?: continue
            targets.add(target)
        }
        if (targets.isEmpty()) return null
        val first = targets[0]
        return if (targets.all { it === first }) first else null
    }

    private fun fieldLabelText(element: PsiElement): String? {
        val type = element.node?.elementType ?: return null
        return when (type) {
            T.IDENTIFIER -> T.semanticName(element.text)
            T.REFERENCE_EXPR, T.NAME -> T.semanticName(element.text.trim()).takeIf { it.isNotEmpty() }
            else -> BloodMemberNames.nameOf(element)
        }
    }

    // ------------------------------------------------------------------
    // Calls
    // ------------------------------------------------------------------
    // ------------------------------------------------------------------
    // Calls
    // ------------------------------------------------------------------

    fun applyCall(callee: BloodReceiver, argTypes: List<BloodType>): BloodReceiver? {
        return when (callee) {
            is BloodReceiver.FunctionValue -> {
                val returnType = members.callReturnType(callee.callable, argTypes) ?: return null
                BloodReceiver.Value(returnType)
            }
            is BloodReceiver.Constructor -> BloodReceiver.Value(callee.info.constructedType(argTypes))
            is BloodReceiver.BuiltinFunction -> {
                val returnType = members.builtinStaticCallResult(callee.ownerType, callee.name, argTypes)
                if (returnType != null) BloodReceiver.Value(returnType) else null
            }
            is BloodReceiver.Value -> when (callee.type) {
                // Calling a property-form builtin result or a `.clone()` result:
                // the value type is already the call result (`s.len()`), or the
                // call is out of scope for type checking; keep the known type.
                is BloodType.Builtin, is BloodType.Resolved, is BloodType.Slice,
                is BloodType.Array, is BloodType.Tuple -> BloodReceiver.Value(callee.type)
                else -> null
            }
            is BloodReceiver.TypeQualifier -> when (val type = callee.type) {
                is BloodType.Resolved -> BloodReceiver.Value(type)
                is BloodType.Builtin -> BloodReceiver.Value(type)
                else -> null
            }
        }
    }

    fun callReturnType(callable: BloodCallable, argTypes: List<BloodType>): BloodType? =
        members.callReturnType(callable, argTypes)

    // ------------------------------------------------------------------
    // Bindings (parameters, type parameters, let/pattern binders)
    // ------------------------------------------------------------------

    private fun computeBindingType(element: PsiElement): BloodType? {
        val kind = element.node?.elementType ?: return null
        return when (kind) {
            T.PARAM -> paramBinderType(element)
            T.TYPE_PARAM -> {
                val name = (element as? BloodNamedElementImpl)?.semanticName ?: BloodMemberNames.nameOf(element)
                if (name != null) BloodType.TypeParam(name) else null
            }
            T.BINDER -> binderType(element)
            else -> null
        }
    }

    private fun paramBinderType(param: PsiElement): BloodType? {
        val file = param.containingFile as? BloodFile ?: return null
        val ctx = BloodTypeContext(file, session.snapshot)
        val env = BloodTypeSyntax.typeParamsInScope(param)
        val owner = ownerTypeAt(param)
        return members.paramTypeOf(param, ctx, param.textRange.startOffset, env, owner)
    }

    private fun binderType(binder: PsiElement): BloodType? {
        var current: PsiElement? = binder.parent
        while (current != null && current !is PsiFile) {
            when (current.node?.elementType) {
                T.LET_DECL -> return letBinderType(binder, current)
                T.FOR_EXPR -> return forBinderType(binder, current)
                T.LOOP_EXPR -> return loopBinderType(binder, current)
                T.CLOSURE -> return closureBinderType(binder, current)
                T.MATCH_ARM -> return matchArmBinderType(binder, current)
                T.IF_EXPR, T.WHILE_EXPR -> {
                    val hit = isPatternBinderType(binder, current)
                    if (hit != null) return hit
                }
                T.PARAM -> return destructuringParamBinderType(binder, current)
                T.CATCH_ARM -> return catchArmBinderType(binder, current)
                T.PATTERN -> return null
                else -> {}
            }
            current = current.parent
        }
        return null
    }

    /**
     * Destructuring parameter binder (`fn f(Point { x }: Point)`): the pattern's
     * annotated type is used to type the binder through the same payload/field
     * mapping as pattern binders.
     */
    private fun destructuringParamBinderType(binder: PsiElement, param: PsiElement): BloodType? {
        val items = BloodPsiNav.significantChildren(param)
        var depth = 0
        var colon = -1
        var patternStart = 0
        for (i in items.indices) {
            val el = items[i]
            val type = el.node.elementType
            when (type) {
                T.LPAREN, T.LBRACE, T.LBRACKET -> depth++
                T.RPAREN, T.RBRACE, T.RBRACKET -> if (depth > 0) depth--
                T.ATTRIBUTE, T.KEYWORD -> {
                    if (i == patternStart && (type === T.ATTRIBUTE || el.text in setOf("mut", "move", "view"))) {
                        patternStart = i + 1
                    }
                }
                T.COLON -> if (depth == 0 && colon < 0) {
                    colon = i
                }
                else -> {}
            }
            if (colon >= 0) break
        }
        if (colon < 0) return null
        val patternType = parseLocalType(items, colon + 1, items.size, param) ?: return null
        val patternItems = if (patternStart < colon) items.subList(patternStart, colon) else emptyList()
        return members.patternBinderType(patternType, patternItems, binder)
    }

    private fun letBinderType(binder: PsiElement, letNode: PsiElement): BloodType? {
        val items = BloodPsiNav.significantChildren(letNode)
        val binderIdx = items.indexOfFirst { it === binder }
        if (binderIdx < 0) return null
        val eq = findTopLevel(items, T.EQ, binderIdx + 1, items.size)
        // Explicit type annotation on a simple `let x: T = ...` binder.
        if (binderIdx + 1 < items.size && items[binderIdx + 1].node.elementType === T.COLON) {
            val end = if (eq >= 0) eq else items.size
            val type = parseLocalType(items, binderIdx + 2, end, letNode)
            if (type != null) return type
        }
        if (eq < 0) return null
        var rhsEnd = items.size
        for (i in eq + 1 until items.size) {
            val el = items[i]
            if (el.node.elementType === T.KEYWORD && el.text == "else") {
                rhsEnd = i
                break
            }
            if (el.node.elementType === T.SEMICOLON) {
                rhsEnd = i
                break
            }
        }
        val rhsType = inferAt(items, rhsEnd - 1, letNode)?.asValueType()
        // Simple binder: `let x = expr`.
        val isSimpleBinder = eq == binderIdx + 1
        if (isSimpleBinder) {
            return rhsType
        }
        // Pattern binder (`let .Some(v) = o`, `let Row { n } = row`).
        val patternItems = items.subList(1, eq)
        return members.patternBinderType(rhsType, patternItems, binder)
    }

    private fun findTopLevel(
        items: List<PsiElement>,
        type: IElementType,
        start: Int,
        endExclusive: Int,
    ): Int {
        var paren = 0
        var bracket = 0
        var brace = 0
        var angle = 0
        for (i in start until endExclusive) {
            val t = items[i].node.elementType
            when (t) {
                T.LPAREN -> paren++
                T.RPAREN -> if (paren > 0) paren--
                T.LBRACKET -> bracket++
                T.RBRACKET -> if (bracket > 0) bracket--
                T.LBRACE -> brace++
                T.RBRACE -> if (brace > 0) brace--
                T.LT -> angle++
                T.GT -> if (angle > 0) angle--
                T.SHR -> angle = (angle - 2).coerceAtLeast(0)
                else -> {}
            }
            if (t === type && paren == 0 && bracket == 0 && brace == 0 && angle == 0) return i
        }
        return -1
    }

    private fun parseLocalType(items: List<PsiElement>, start: Int, end: Int, container: PsiElement): BloodType? {
        val file = container.containingFile as? BloodFile ?: return null
        val ctx = BloodTypeContext(file, session.snapshot)
        val env = BloodTypeSyntax.typeParamsInScope(container)
        val owner = ownerTypeAt(container)
        return BloodTypeSyntax.parseTypeItems(items, start, end, ctx, container.textRange.startOffset, env, owner)
    }

    private fun forBinderType(binder: PsiElement, forNode: PsiElement): BloodType? {
        val items = BloodPsiNav.significantChildren(forNode)
        val binderIdx = items.indexOfFirst { it === binder }
        if (binderIdx < 0) return null
        // Explicit annotation is not part of the for pattern grammar, but accept one.
        if (binderIdx + 1 < items.size && items[binderIdx + 1].node.elementType === T.COLON) {
            var end = binderIdx + 2
            while (end < items.size) {
                val el = items[end]
                if (el.node.elementType === T.CONTEXTUAL_KEYWORD && el.text == "in") break
                if (el.node.elementType === T.BLOCK) break
                end++
            }
            val type = parseLocalType(items, binderIdx + 2, end, forNode)
            if (type != null) return type
        }
        var inIdx = -1
        for (i in binderIdx + 1 until items.size) {
            val el = items[i]
            if (el.node.elementType === T.CONTEXTUAL_KEYWORD && el.text == "in") {
                inIdx = i
                break
            }
            if (el.node.elementType === T.BLOCK) break
        }
        if (inIdx < 0) return null
        var end = items.size
        for (i in inIdx + 1 until items.size) {
            if (items[i].node.elementType === T.BLOCK || items[i].node.elementType === T.LBRACE) {
                end = i
                break
            }
        }
        val iterable = inferAt(items, end - 1, forNode)?.asValueType()
        return elementTypeOf(iterable)
    }

    private fun loopBinderType(binder: PsiElement, loopNode: PsiElement): BloodType? {
        val items = BloodPsiNav.significantChildren(loopNode)
        val binderIdx = items.indexOfFirst { it === binder }
        if (binderIdx < 0) return null
        if (binderIdx + 1 < items.size && items[binderIdx + 1].node.elementType === T.COLON) {
            var end = binderIdx + 2
            while (end < items.size) {
                val t = items[end].node.elementType
                if (t === T.EQ || t === T.COMMA || t === T.RPAREN) break
                end++
            }
            val type = parseLocalType(items, binderIdx + 2, end, loopNode)
            if (type != null) return type
        }
        if (binderIdx + 1 < items.size && items[binderIdx + 1].node.elementType === T.EQ) {
            var end = binderIdx + 2
            var paren = 0
            while (end < items.size) {
                val t = items[end].node.elementType
                when (t) {
                    T.LPAREN -> paren++
                    T.RPAREN -> if (paren == 0) break else paren--
                    T.COMMA -> if (paren == 0) break
                    T.BLOCK -> break
                    else -> {}
                }
                end++
            }
            return inferAt(items, end - 1, loopNode)?.asValueType()
        }
        return null
    }

    private fun closureBinderType(binder: PsiElement, closure: PsiElement): BloodType? {
        val items = BloodPsiNav.significantChildren(closure)
        val binderIdx = items.indexOfFirst { it === binder }
        if (binderIdx < 0) return null
        if (binderIdx + 1 < items.size && items[binderIdx + 1].node.elementType === T.COLON) {
            var end = binderIdx + 2
            while (end < items.size) {
                val t = items[end].node.elementType
                if (t === T.COMMA || t === T.FAT_ARROW || t === T.FAT_ARROW) break
                if (t === T.RPAREN) break
                end++
            }
            return parseLocalType(items, binderIdx + 2, end, closure)
        }
        return null
    }

    private fun matchArmBinderType(binder: PsiElement, arm: PsiElement): BloodType? {
        val scrutinee = matchScrutineeType(arm) ?: return null
        val armItems = BloodPsiNav.significantChildren(arm)
        return members.patternBinderType(scrutinee, armItems, binder)
    }

    private fun isPatternBinderType(binder: PsiElement, node: PsiElement): BloodType? {
        val items = BloodPsiNav.significantChildren(node)
        val binderIdx = items.indexOfFirst { it === binder }
        if (binderIdx < 0) return null
        // Only binders introduced after an `is` pattern operator belong to this path.
        var isIdx = -1
        for (i in binderIdx - 1 downTo 0) {
            val el = items[i]
            if (el.node.elementType === T.CONTEXTUAL_KEYWORD && el.text == "is") {
                isIdx = i
                break
            }
            if (el.node.elementType === T.BLOCK || el.node.elementType === T.LBRACE) break
        }
        if (isIdx <= 0) return null
        val scrutinee = inferAt(items, isIdx - 1, node)?.asValueType()
        val patternItems = items.subList(isIdx + 1, items.size)
        return members.patternBinderType(scrutinee, patternItems, binder)
    }

    /**
     * Types catch-arm pattern binders from the failure types of calls in the
     * corresponding try region (`fails { ... }` clauses and `Result` error
     * types), matching the pattern's type/variant name so fields from unrelated
     * error types are never applied. Ambiguous matches stay unknown.
     */
    private fun catchArmBinderType(binder: PsiElement, arm: PsiElement): BloodType? {
        val catchExpr = ancestorOfType(arm, T.CATCH_EXPR) ?: return null
        val armItems = BloodPsiNav.significantChildren(arm)
        var arrow = -1
        for (i in armItems.indices) {
            if (armItems[i].node.elementType === T.FAT_ARROW) {
                arrow = i
                break
            }
        }
        val binderIdx = armItems.indexOfFirst { it === binder }
        if (binderIdx < 0) return null
        if (arrow >= 0 && binderIdx > arrow) return null
        val patternItems = if (arrow > 0) armItems.subList(0, arrow) else armItems
        val failureTypes = tryFailureTypesForCatch(catchExpr)
        if (failureTypes.isEmpty()) return null

        val leadingDot = patternItems.firstOrNull()?.node?.elementType === T.DOT
        val names = ArrayList<String>()
        for (el in patternItems) {
            if (el.node.elementType === T.REFERENCE_EXPR) names.add(T.semanticName(el.text))
        }
        if (names.isEmpty()) return null

        val results = ArrayList<BloodType>()
        for (type in failureTypes) {
            val normalized = members.normalizeAliasType(type)
            if (!patternMatchesFailureType(normalized, names, leadingDot)) continue
            val bound = members.patternBinderType(type, patternItems, binder) ?: continue
            results.add(bound)
        }
        if (results.isEmpty()) return null
        return members.unifyResultTypes(results)
    }

    private fun patternMatchesFailureType(
        normalized: BloodType,
        names: List<String>,
        leadingDot: Boolean,
    ): Boolean {
        if (names.isEmpty()) return false
        return when (normalized) {
            is BloodType.Resolved -> {
                val decl = normalized.decl
                val declName = decl.semanticName ?: return false
                when (decl.kind) {
                    T.STRUCT_DECL -> !leadingDot && names.lastOrNull() == declName
                    T.ENUM_DECL -> {
                        if (leadingDot) {
                            true // patternBinderType verifies the variant exists on this enum
                        } else {
                            names.size >= 2 && names[names.size - 2] == declName
                        }
                    }
                    else -> false
                }
            }
            is BloodType.Builtin -> when (normalized.name) {
                "Option", "Result" -> leadingDot || normalized.name in names
                else -> false
            }
            else -> false
        }
    }

    private fun elementTypeOf(type: BloodType?): BloodType? = when (type) {
        null -> null
        is BloodType.Slice -> type.element
        is BloodType.Array -> type.element
        is BloodType.Tuple -> type.elements.firstOrNull()
        is BloodType.Builtin -> when (type.name) {
            "Vec", "Set", "buf", "Shared", "Mutex", "Atomic" -> type.args.getOrNull(0)
            "Map", "OrderedMap" -> type.args.takeIf { it.size >= 2 }?.let { BloodType.Tuple(listOf(it[0], it[1])) }
            "Option" -> type.args.getOrNull(0)
            "Box" -> type.args.getOrNull(0)
            "str", "String", "Substring" -> BloodType.Builtin("char")
            else -> null
        }
        else -> null
    }

    // ------------------------------------------------------------------
    // Owner / Self type
    // ------------------------------------------------------------------

    private fun ownerTypeOfOp(op: PsiElement): BloodType? {
        val parent = op.parent ?: return null
        return when (parent.node?.elementType) {
            T.IMPL_DECL -> implTargetType(parent)
            T.TRAIT_DECL, T.SERVICE_DECL, T.LAYER_DECL -> {
                val named = parent as? BloodNamedElementImpl ?: return null
                val names = BloodTypeSyntax.typeParamNamesOf(named)
                BloodType.Resolved(named, names.map { BloodType.TypeParam(it) })
            }
            else -> null
        }
    }

    private fun implTargetType(impl: PsiElement): BloodType? {
        val file = impl.containingFile as? BloodFile ?: return null
        val model = BloodFileModel.get(file)
        val record = parseImpl(impl, file, model) ?: return null
        val ctx = BloodTypeContext(file, session.snapshot)
        val items = BloodPsiNav.significantChildren(impl)
        val env = record.typeParamNames.associateWith { BloodType.TypeParam(it) }
        return BloodTypeSyntax.parseTypeItems(
            items, record.targetStartIndex, record.targetEndIndex, ctx,
            impl.textRange.startOffset, env, null,
        )
    }

    private fun companionOwnerType(fn: BloodNamedElementImpl): BloodType? {
        val owners = fn.ownerSegments
        if (owners.isEmpty()) return null
        val file = fn.containingFile as? BloodFile ?: return null
        val model = BloodFileModel.get(file)
        val namespace = model.namespaceAt(fn.textRange.startOffset)
        val decl: BloodTopLevelDecl? = if (owners.size == 1) {
            BloodLookup.sameNamespaceLookup(owners[0], fn.textRange.startOffset, file, model, session.snapshot)
        } else {
            val joined = owners.joinToString(".")
            BloodLookup.qualifiedLookup(joined, file, model, session.snapshot)
                ?: BloodLookup.qualifiedLookup(BloodLookup.qualify(namespace, joined), file, model, session.snapshot)
        }
        if (decl == null || decl.kind !in T.TYPE_LIKE_KINDS) return null
        val names = BloodTypeSyntax.typeParamNamesOf(decl.element)
        return BloodType.Resolved(decl.element, names.map { BloodType.TypeParam(it) })
    }

    // ------------------------------------------------------------------
    // Constants
    // ------------------------------------------------------------------

    private fun topLevelConstType(constDecl: PsiElement): BloodType? {
        val file = constDecl.containingFile as? BloodFile ?: return null
        val ctx = BloodTypeContext(file, session.snapshot)
        val items = BloodPsiNav.significantChildren(constDecl)
        val colon = findTopLevel(items, T.COLON, 0, items.size)
        val eq = findTopLevel(items, T.EQ, 0, items.size)
        if (colon >= 0) {
            val end = if (eq > colon) eq else items.size
            val type = BloodTypeSyntax.parseTypeItems(
                items, colon + 1, end, ctx, constDecl.textRange.startOffset,
                BloodTypeSyntax.typeParamsInScope(constDecl), null,
            )
            if (type != null) return type
        }
        if (eq > 0) {
            // Inferred const from a literal only (no cross-file expression engine).
            val end = items.size
            if (end > eq + 1) {
                val last = items[end - 1]
                val t = last.node.elementType
                if (t === T.STRING || t === T.STRING_LITERAL || t === T.RAW_STRING || t === T.BLOCK_STRING) {
                    return BloodType.Builtin("str")
                }
                if (t === T.INTEGER) return BloodType.Builtin("u64")
                if (t === T.FLOAT) return BloodType.Builtin("f64")
                if (t === T.CHAR) return BloodType.Builtin("char")
            }
        }
        return null
    }
}
