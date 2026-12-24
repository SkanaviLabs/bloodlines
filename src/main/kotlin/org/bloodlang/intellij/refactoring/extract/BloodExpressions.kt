// Copyright 2026 Stanislav Yurin, AI Security Engineering LLC d/b/a Skanavi Labs
// SPDX-License-Identifier: Apache-2.0

package org.bloodlang.intellij.refactoring.extract

import com.intellij.psi.PsiElement
import com.intellij.psi.PsiErrorElement
import com.intellij.psi.PsiFile
import com.intellij.psi.tree.IElementType
import com.intellij.psi.util.PsiTreeUtil
import org.bloodlang.intellij.BloodTypes as T
import org.bloodlang.intellij.psi.BloodFile
import org.bloodlang.intellij.psi.BloodNamedElementImpl
import org.bloodlang.intellij.psi.BloodReferenceExprImpl
import org.bloodlang.intellij.resolve.BloodFieldLabels
import org.bloodlang.intellij.resolve.BloodFileModel
import org.bloodlang.intellij.resolve.BloodProjectIndex
import org.bloodlang.intellij.semantics.BloodReceiver
import org.bloodlang.intellij.semantics.BloodSemanticSession
import org.bloodlang.intellij.semantics.BloodType
import org.bloodlang.intellij.semantics.asValueType

/** How a callee takes a parameter, as written in its signature. */
internal enum class BloodAccessMode { READ, MUT, MOVE, UNKNOWN }

/**
 * Questions the refactorings ask about expression nodes: is this a value, what
 * runs before it, does it change or consume a local, what is its type.
 */
internal class BloodExpressions(val file: BloodFile) {

    val session: BloodSemanticSession = BloodSemanticSession(file, BloodProjectIndex.getInstance(file.project).snapshot())
    val model: BloodFileModel = BloodFileModel.get(file)

    // ------------------------------------------------------------------
    // Purity
    // ------------------------------------------------------------------

    /** True when evaluating [element] may do something other than read values. */
    fun mayHaveSideEffects(element: PsiElement): Boolean {
        val type = element.node.elementType
        if (type in EFFECT_TYPES) return true
        if (type === T.CALL_EXPR && !isPureCall(element)) return true
        // The body of a closure literal runs only when the closure is called.
        if (type === T.CLOSURE) return false
        return children(element).any { mayHaveSideEffects(it) }
    }

    /** True when [element] is built from literals only, so its value never depends on when it runs. */
    fun isConstant(element: PsiElement): Boolean =
        PsiTreeUtil.findChildOfType(element, BloodReferenceExprImpl::class.java, false) == null &&
            !mayHaveSideEffects(element)

    private fun isPureCall(call: PsiElement): Boolean {
        val callee = calleeOf(call) ?: return false
        if (session.inference.inferReceiverAt(callee) is BloodReceiver.Constructor) return true
        val name = calleeReference(call) ?: return false
        return name.reference.resolve() == null && isBuiltinReceiver(call) && isReadOnlyBuiltin(name.identifierText)
    }

    private fun isBuiltinReceiver(call: PsiElement): Boolean {
        val name = calleeReference(call) ?: return false
        val dot = prevSignificant(name)?.takeIf { it.node.elementType === T.DOT } ?: return false
        return when (session.inference.inferReceiverBeforeDot(dot)?.asValueType()) {
            is BloodType.Builtin, is BloodType.Slice, is BloodType.Array -> true
            else -> false
        }
    }

    // ------------------------------------------------------------------
    // Calls
    // ------------------------------------------------------------------

    fun calleeOf(call: PsiElement): PsiElement? = children(call).firstOrNull { isExpression(it) }

    /** The last name of the callee path (`push` in `v.push(1)`). */
    fun calleeReference(call: PsiElement): BloodReferenceExprImpl? {
        val callee = calleeOf(call) ?: return null
        if (callee.node.elementType !== T.PATH_EXPR && callee.node.elementType !== T.FIELD_EXPR) return null
        return children(callee).lastOrNull() as? BloodReferenceExprImpl
    }

    fun calleeDeclaration(call: PsiElement): BloodNamedElementImpl? =
        calleeReference(call)?.reference?.resolve() as? BloodNamedElementImpl

    /** How the callee of [call] takes its dot-call receiver. */
    fun receiverMode(call: PsiElement): BloodAccessMode {
        val declaration = calleeDeclaration(call)
        if (declaration != null) {
            return declaration.parameters.firstOrNull()?.let { modeOf(it) } ?: BloodAccessMode.UNKNOWN
        }
        val name = calleeReference(call)?.identifierText ?: return BloodAccessMode.UNKNOWN
        return if (isBuiltinReceiver(call) && isReadOnlyBuiltin(name)) BloodAccessMode.READ else BloodAccessMode.UNKNOWN
    }

    /** How the callee takes the positional [argument]. */
    private fun argumentMode(argument: PsiElement): BloodAccessMode {
        children(argument).firstOrNull()?.let { first ->
            if (isKeyword(first, "mut")) return BloodAccessMode.MUT
            if (isKeyword(first, "move")) return BloodAccessMode.MOVE
        }
        if (argument.node.elementType === T.NAMED_ARGUMENT) return BloodAccessMode.MOVE // it fills a struct field
        val list = argument.parent ?: return BloodAccessMode.UNKNOWN
        val call = list.parent ?: return BloodAccessMode.UNKNOWN
        if (call.node.elementType !== T.CALL_EXPR) return BloodAccessMode.UNKNOWN
        val callee = calleeOf(call) ?: return BloodAccessMode.UNKNOWN
        val receiver = session.inference.inferReceiverAt(callee)
        if (receiver is BloodReceiver.Constructor) return BloodAccessMode.MOVE
        val function = (receiver as? BloodReceiver.FunctionValue)?.callable ?: return BloodAccessMode.UNKNOWN
        val declaration = function.declaration as? BloodNamedElementImpl ?: return BloodAccessMode.UNKNOWN
        val index = children(list).filter { it.node.elementType === T.ARGUMENT }.indexOf(argument) +
            if (function.dropFirstParam) 1 else 0
        return declaration.parameters.getOrNull(index)?.let { modeOf(it) } ?: BloodAccessMode.UNKNOWN
    }

    private fun modeOf(param: PsiElement): BloodAccessMode {
        val marker = listOfNotNull(prevSignificant(param), children(param).firstOrNull())
        return when {
            marker.any { isKeyword(it, "mut") } -> BloodAccessMode.MUT
            marker.any { isKeyword(it, "move") } -> BloodAccessMode.MOVE
            else -> BloodAccessMode.READ
        }
    }

    // ------------------------------------------------------------------
    // Places
    // ------------------------------------------------------------------

    /** The use of a place such as `v`, `v.items` or `v[0]`. */
    class PlaceUse(
        val mode: BloodAccessMode,
        /** True when a method is called on the place. */
        val isReceiver: Boolean = false,
        val receiverType: BloodType? = null,
        /** The widest place expression, for example `p.items` for the name `p` in `f(p.items)`. */
        val place: PsiElement? = null,
    ) {
        val isMarkedMove: Boolean
            get() = place != null && prevSignificant(place)?.let { isKeyword(it, "move") } == true
    }

    /**
     * Follows [element] (a name or a place expression) outwards through field
     * accesses and indexing, and reports how the resulting place is used.
     */
    fun placeUse(element: PsiElement): PlaceUse {
        var place = element
        while (true) {
            val parent = place.parent ?: return PlaceUse(BloodAccessMode.UNKNOWN)
            val type = parent.node.elementType
            val isBase = children(parent).firstOrNull() === place
            val isMember = type === T.FIELD_EXPR && isBase || place is BloodReferenceExprImpl && type === T.PATH_EXPR
            if (isMember) {
                val call = parent.parent.takeIf { it.node.elementType === T.CALL_EXPR && calleeOf(it) === parent }
                val method = call?.let { calleeReference(it) }
                if (call != null && method != null && method !== place) {
                    val dot = prevSignificant(method)
                    val receiverType = dot?.let { session.inference.inferReceiverBeforeDot(it) }?.asValueType()
                    return PlaceUse(receiverMode(call), isReceiver = true, receiverType = receiverType)
                }
            }
            if (!isMember && type !== T.PAREN_EXPR && !(type === T.INDEX_EXPR && isBase)) {
                return PlaceUse(modeInParent(place, parent, type, isBase), place = place)
            }
            place = parent
        }
    }

    private fun modeInParent(place: PsiElement, parent: PsiElement, type: IElementType, isBase: Boolean): BloodAccessMode {
        prevSignificant(place)?.let { marker ->
            if (isKeyword(marker, "mut")) return BloodAccessMode.MUT
            if (isKeyword(marker, "move")) return BloodAccessMode.MOVE
        }
        return when (type) {
            T.ASSIGN_EXPR -> if (isBase) BloodAccessMode.MUT else BloodAccessMode.MOVE
            T.ARGUMENT, T.NAMED_ARGUMENT -> argumentMode(parent)
            T.BINARY_EXPR -> if (operator(parent) === T.QQ) BloodAccessMode.MOVE else BloodAccessMode.READ
            T.STRING_HOLE, T.IS_EXPR, T.MATCH_EXPR, T.FOR_EXPR, T.UNARY_EXPR, T.INDEX_EXPR, T.RANGE_EXPR,
            T.IF_EXPR, T.WHILE_EXPR, T.ASSERT_EXPR -> BloodAccessMode.READ
            else -> BloodAccessMode.MOVE
        }
    }

    /** A named place (`x`, `p.x`, `v[0]`) rather than a computed value. */
    fun isPlace(element: PsiElement): Boolean = when (element.node.elementType) {
        T.PAREN_EXPR, T.FIELD_EXPR, T.INDEX_EXPR -> children(element).firstOrNull { isExpression(it) }?.let { isPlace(it) } ?: false
        T.PATH_EXPR, T.REFERENCE_EXPR -> {
            val first = element as? BloodReferenceExprImpl ?: children(element).firstOrNull() as? BloodReferenceExprImpl
            first != null && model.resolveLocal(first.identifierText, first.textRange.startOffset) != null
        }
        else -> false
    }

    // ------------------------------------------------------------------
    // Types
    // ------------------------------------------------------------------

    /**
     * Type of [expression], or null when it is unknown or depends on a literal
     * whose type comes from its surroundings (`1`, `','`, `2.0`).
     */
    fun typeOf(expression: PsiElement): BloodType? {
        val operands = children(expression).filter { isExpression(it) }
        return when (expression.node.elementType) {
            T.PAREN_EXPR, T.MOVE_EXPR -> operands.singleOrNull()?.let { typeOf(it) }
            T.UNARY_EXPR -> operands.lastOrNull()?.let { typeOf(it) }
            T.LITERAL_EXPR -> if (isUntypedLiteral(expression)) null else inferred(expression)
            T.BINARY_EXPR -> {
                val left = operands.firstOrNull() ?: return null
                val right = operands.lastOrNull() ?: return null
                when (operator(expression)) {
                    in COMPARISONS -> BloodType.Builtin("bool")
                    T.SHL, T.SHR -> typeOf(left)
                    // `??` also replaces a failure, and then the left side has the plain type.
                    T.QQ -> typeOf(left)?.let { optionPayload(it) ?: it }
                    in ARITHMETIC -> {
                        val leftType = typeOf(left)
                        val rightType = typeOf(right)
                        when {
                            leftType == null && isUntypedLiteral(left) -> rightType
                            rightType == null && isUntypedLiteral(right) -> leftType
                            leftType == rightType -> leftType
                            else -> null
                        }
                    }
                    else -> null
                }
            }
            T.PATH_EXPR -> {
                val only = children(expression).singleOrNull() as? BloodReferenceExprImpl
                val local = only?.let { model.resolveLocal(it.identifierText, it.textRange.startOffset) }
                if (local != null) bindingType(local.element) else inferred(expression)
            }
            T.FIELD_EXPR, T.INDEX_EXPR, T.IS_EXPR -> inferred(expression)
            T.PROPAGATE_EXPR -> operands.firstOrNull()?.let { typeOf(it) }?.let { optionPayload(it) ?: it }
            // Every branch has the same type, so one that is known settles it.
            T.IF_EXPR -> operands.drop(1).firstNotNullOfOrNull { typeOf(it) }
            T.BLOCK -> BloodBlockStatements.statements(expression).lastOrNull()?.node?.takeIf { isExpression(it) }?.let { typeOf(it) }
            T.MATCH_EXPR -> children(expression).filter { it.node.elementType === T.MATCH_ARM }
                .firstNotNullOfOrNull { arm -> children(arm).lastOrNull()?.takeIf { isExpression(it) }?.let { typeOf(it) } }
            T.TRY_EXPR, T.CATCH_EXPR -> operands.firstOrNull()?.takeIf {
                it.node.elementType === T.CATCH_EXPR || children(expression).any { part -> part.node.elementType === T.CATCH_ARM }
            }?.let { typeOf(it) }
            T.CONSTRUCT_EXPR -> inferred(expression)?.takeIf { it.arguments().isEmpty() || !hasUntypedLiteral(expression) }
            T.CALL_EXPR -> {
                val generic = calleeDeclaration(expression)?.let { it.node.findChildByType(T.TYPE_PARAM_LIST) != null } ?: true
                if (generic && hasUntypedLiteral(expression)) null else inferred(expression)
            }
            else -> if (hasUntypedLiteral(expression)) null else inferred(expression)
        }
    }

    /** Type of a parameter or `let`/pattern binder, under the same rule as [typeOf]. */
    fun bindingType(binding: PsiElement): BloodType? {
        val let = binding.parent
        if (let?.node?.elementType === T.LET_DECL && let.node.findChildByType(T.COLON) == null) {
            val direct = children(let).getOrNull(1) === binding
            val initializer = children(let).lastOrNull { isExpression(it) && it.node.elementType !== T.BLOCK }
                ?: children(let).lastOrNull { isExpression(it) }
            if (direct && initializer != null) return typeOf(initializer)
        }
        if (let?.node?.elementType === T.FOR_EXPR) {
            val range = children(let).firstOrNull { isExpression(it) }?.takeIf { it.node.elementType === T.RANGE_EXPR }
            if (range != null) return children(range).filter { isExpression(it) }.firstNotNullOfOrNull { typeOf(it) }
        }
        if (binding.node.elementType === T.BINDER && derivesFromLiteral(binding)) return null
        return session.inference.inferBindingType(binding)?.takeIf { it != BloodType.Unknown }
    }

    /** A pattern, loop or closure binder whose value may be an unsuffixed literal. */
    private fun derivesFromLiteral(binder: PsiElement): Boolean {
        val owner = generateSequence(binder.parent) { it.parent }.firstOrNull { it.node.elementType in BINDER_OWNERS } ?: return false
        val parts = children(owner)
        if (parts.dropWhile { it !== binder }.getOrNull(1)?.node?.elementType === T.COLON) return false
        val source = when (owner.node.elementType) {
            T.MATCH_ARM -> children(owner.parent).firstOrNull { isExpression(it) }
            T.FOR_EXPR, T.IS_EXPR, T.LET_DECL -> parts.firstOrNull { isExpression(it) }
            T.LOOP_EXPR -> parts.dropWhile { it !== binder }.firstOrNull { isExpression(it) }
            T.CLOSURE -> owner.parent
            else -> null
        }
        return source != null && hasUntypedLiteral(source)
    }

    private fun inferred(expression: PsiElement): BloodType? =
        session.inference.inferReceiverAt(expression)?.asValueType()?.takeIf { it != BloodType.Unknown }

    /** The single type the surrounding code asks of [expression], if there is exactly one. */
    fun expectedType(expression: PsiElement): BloodType? {
        val parent = expression.parent
        return when (parent.node.elementType) {
            T.RANGE_EXPR -> children(parent).filter { isExpression(it) && it !== expression }.firstNotNullOfOrNull { typeOf(it) }
            T.NAMED_ARGUMENT -> {
                val field = parent.references.firstOrNull()?.resolve() as? BloodNamedElementImpl ?: return null
                (field.memberOwner as? BloodNamedElementImpl)?.let { session.members.fieldTypeOf(it, field, emptyList()) }
            }
            else -> session.inference.inferExpectedTypesAt(expression).singleOrNull()
        }
    }

    fun isUntypedLiteral(expression: PsiElement): Boolean = when (expression.node.elementType) {
        T.PAREN_EXPR, T.UNARY_EXPR, T.BINARY_EXPR -> {
            val operands = children(expression).filter { isExpression(it) }
            operands.isNotEmpty() && operands.all { isUntypedLiteral(it) }
        }
        T.LITERAL_EXPR -> children(expression).singleOrNull()?.let { token ->
            when (token.node.elementType) {
                T.CHAR -> true
                T.INTEGER, T.FLOAT -> {
                    // In `0xf32` the tail is digits, not a suffix.
                    val suffix = if (token.text.startsWith("0x", ignoreCase = true)) INTEGER_SUFFIX else NUMBER_SUFFIX
                    !suffix.containsMatchIn(token.text)
                }
                else -> false
            }
        } ?: false
        else -> false
    }

    private fun hasUntypedLiteral(expression: PsiElement): Boolean =
        PsiTreeUtil.collectElements(expression) { it.node.elementType === T.LITERAL_EXPR && isUntypedLiteral(it) }.isNotEmpty()

    fun isOptionOrResult(type: BloodType): Boolean = (type as? BloodType.Builtin)?.name in setOf("Option", "Result") ||
        (type as? BloodType.Resolved)?.decl?.semanticName in setOf("Option", "Result")

    private fun optionPayload(type: BloodType): BloodType? = if (isOptionOrResult(type)) type.arguments().firstOrNull() else null

    /** True when values of [type] are copied by plain use; false when unknown. */
    fun isCopy(type: BloodType?): Boolean = when (type) {
        is BloodType.Builtin -> type.name in SCALARS
        is BloodType.Tuple -> type.elements.all { isCopy(it) }
        is BloodType.Array -> isCopy(type.element)
        is BloodType.Resolved -> derivesCopy(type.decl)
        else -> false
    }

    private fun derivesCopy(declaration: BloodNamedElementImpl): Boolean {
        if (children(declaration).any { it.node.elementType === T.CONTEXTUAL_KEYWORD && it.text == "copy" }) return true
        return attributesOf(declaration).any { DERIVE_COPY.containsMatchIn(it.text) }
    }

    /** Spelling of [type] at [offset], or null when no exact spelling is known. */
    fun render(type: BloodType?, offset: Int): String? = when (type) {
        is BloodType.Builtin -> when {
            type.name in NOT_SOURCE_TYPES -> null
            type.args.isEmpty() -> type.name
            else -> renderAll(type.args, offset)?.let { "${type.name}<$it>" }
        }
        is BloodType.Resolved -> {
            val declaration = type.decl
            val home = (declaration.containingFile as? BloodFile)?.let { BloodFileModel.get(it).namespaceAt(declaration.textRange.startOffset) }
            val path = (declaration.ownerSegments + listOfNotNull(declaration.nameIdentifier?.text)).joinToString(".")
            val name = if (home.isNullOrEmpty() || home == model.namespaceAt(offset)) path else "$home.$path"
            if (type.args.isEmpty()) name else renderAll(type.args, offset)?.let { "$name<$it>" }
        }
        is BloodType.Tuple -> renderAll(type.elements, offset)?.let { "($it)" }
        is BloodType.Array -> type.size?.let { size -> render(type.element, offset)?.let { "[$it; $size]" } }
        is BloodType.Slice -> render(type.element, offset)?.let { "[$it]" }
        else -> null
    }

    private fun renderAll(types: List<BloodType>, offset: Int): String? {
        val parts = types.map { render(it, offset) ?: return null }
        return parts.joinToString(", ")
    }

    companion object {
        /** Nodes that produce a value and can be replaced by a name or a call. */
        val VALUE_TYPES: Set<IElementType> = setOf(
            T.LITERAL_EXPR, T.PATH_EXPR, T.PAREN_EXPR, T.TUPLE_EXPR, T.LIST_EXPR, T.COMPREHENSION_EXPR,
            T.UNARY_EXPR, T.BINARY_EXPR, T.RANGE_EXPR, T.IS_EXPR, T.FIELD_EXPR, T.INDEX_EXPR, T.CALL_EXPR,
            T.PROPAGATE_EXPR, T.CONSTRUCT_EXPR, T.TAGGED_STRING_EXPR, T.TRY_EXPR, T.CATCH_EXPR, T.IF_EXPR,
            T.MATCH_EXPR, T.LOOP_EXPR, T.FOR_EXPR, T.WHILE_EXPR, T.BLOCK, T.PROVIDE_EXPR, T.SCOPE_EXPR,
            T.WITH_TIMEOUT_EXPR, T.ALL_EXPR, T.RACE_EXPR, T.RACE_OK_EXPR, T.PINNED_EXPR,
        )

        /** Expression nodes that are not values a name could stand for. */
        private val OTHER_EXPRESSION_TYPES: Set<IElementType> = setOf(
            T.ASSIGN_EXPR, T.RETURN_EXPR, T.BREAK_EXPR, T.CONTINUE_EXPR, T.DEFER_EXPR, T.ERRDEFER_EXPR, T.FAIL_EXPR,
            T.ASSERT_EXPR, T.FORK_EXPR, T.QUOTE_EXPR, T.HOLE_EXPR, T.SPLICE_EXPR, T.MOVE_EXPR, T.CLOSURE,
            T.TYPE_APPLICATION_EXPR, T.OLD_SYNTAX_EXPR, T.ERROR_EXPR,
        )

        private val EFFECT_TYPES: Set<IElementType> = setOf(
            T.ASSIGN_EXPR, T.RETURN_EXPR, T.BREAK_EXPR, T.CONTINUE_EXPR, T.DEFER_EXPR, T.ERRDEFER_EXPR, T.FAIL_EXPR,
            T.ASSERT_EXPR, T.FORK_EXPR, T.QUOTE_EXPR, T.SPLICE_EXPR, T.MOVE_EXPR, T.PROPAGATE_EXPR,
            T.TAGGED_STRING_EXPR, T.PROVIDE_EXPR, T.SCOPE_EXPR, T.WITH_TIMEOUT_EXPR, T.ALL_EXPR, T.RACE_EXPR,
            T.RACE_OK_EXPR, T.LOOP_EXPR, T.WHILE_EXPR, T.OLD_SYNTAX_EXPR, T.ERROR_EXPR,
        )

        private val BINDER_OWNERS: Set<IElementType> =
            setOf(T.LET_DECL, T.FOR_EXPR, T.LOOP_EXPR, T.MATCH_ARM, T.CATCH_ARM, T.IS_EXPR, T.CLOSURE, T.PARAM)

        private val ARITHMETIC: Set<IElementType?> =
            setOf(T.PLUS, T.MINUS, T.STAR, T.SLASH, T.PERCENT, T.AMP, T.PIPE, T.CARET)
        private val COMPARISONS: Set<IElementType?> =
            setOf(T.EQEQ, T.NEQ, T.LT, T.LE, T.GT, T.GE, T.AMPAMP, T.PIPE_PIPE)

        private val SCALARS = setOf(
            "u8", "u16", "u32", "u64", "i8", "i16", "i32", "i64", "f16", "f32", "f64", "bool", "()",
        )

        /** Names the inference engine uses internally that are not Blood types. */
        private val NOT_SOURCE_TYPES = setOf("char", "usize", "isize", "u128", "i128", "?")

        private val INTEGER_SUFFIX = Regex("[iu](8|16|32|64)$")
        private val NUMBER_SUFFIX = Regex("[iuf](8|16|32|64)$")
        private val DERIVE_COPY = Regex("@derive\\s*\\([^)]*\\bCopy\\b")

        /** Methods of built-in types that only read their receiver and have no other effect. */
        private val READ_ONLY_BUILTINS = setOf("len", "is_empty", "contains", "clone", "to_owned", "eq", "cmp", "starts_with", "ends_with")
        private val CONVERSION = Regex("to_[iuf](8|16|32|64)")

        private fun isReadOnlyBuiltin(name: String): Boolean = name in READ_ONLY_BUILTINS || CONVERSION.matches(name)

        fun isExpression(element: PsiElement): Boolean {
            val type = element.node.elementType
            return type in VALUE_TYPES || type in OTHER_EXPRESSION_TYPES
        }

        fun children(element: PsiElement): List<PsiElement> =
            generateSequence(element.firstChild) { it.nextSibling }
                .filter { !BloodRefactorText.isWhitespaceOrCommentLeaf(it) && it !is PsiErrorElement }
                .toList()

        fun prevSignificant(element: PsiElement): PsiElement? =
            generateSequence(element.prevSibling) { it.prevSibling }
                .firstOrNull { !BloodRefactorText.isWhitespaceOrCommentLeaf(it) }

        fun nextSignificant(element: PsiElement): PsiElement? =
            generateSequence(element.nextSibling) { it.nextSibling }
                .firstOrNull { !BloodRefactorText.isWhitespaceOrCommentLeaf(it) }

        fun isKeyword(element: PsiElement, word: String): Boolean =
            element.node.elementType === T.KEYWORD && element.text == word

        fun operator(binary: PsiElement): IElementType? =
            children(binary).firstOrNull { !isExpression(it) }?.node?.elementType

        /** Attributes written before [declaration] (siblings in the tree) or inside it. */
        fun attributesOf(declaration: PsiElement): List<PsiElement> =
            generateSequence(prevSignificant(declaration)) { prevSignificant(it) }
                .takeWhile { it.node.elementType === T.ATTRIBUTE }.toList() +
                children(declaration).filter { it.node.elementType === T.ATTRIBUTE }

        /** The function, operation or test whose body contains [element]. */
        fun enclosingCallable(element: PsiElement): PsiElement? =
            generateSequence(element) { it.parent }.takeWhile { it !is PsiFile }
                .firstOrNull { it.node.elementType in setOf(T.FN_DECL, T.OP_DECL, T.TEST_DECL) }

        fun references(root: PsiElement): List<BloodReferenceExprImpl> =
            PsiTreeUtil.findChildrenOfAnyType(root, false, BloodReferenceExprImpl::class.java).toList()

        /**
         * The edit that puts [text] in the place of [expression]. A shorthand
         * field becomes `field: text` and a `$name` hole becomes `${text}`.
         */
        fun replacement(expression: PsiElement, text: String): BloodTextEdit {
            val hole = expression.parent
            return when {
                BloodFieldLabels.isShorthandReference(expression) ->
                    BloodTextEdit(expression.textRange, "${expression.text}: $text")
                hole?.node?.elementType === T.STRING_HOLE && hole.node.findChildByType(T.STRING_NAME_START) != null ->
                    BloodTextEdit(hole.textRange, "\${$text}")
                else -> BloodTextEdit(expression.textRange, text)
            }
        }
    }
}
