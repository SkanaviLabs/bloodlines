// Copyright 2026 Stanislav Yurin, AI Security Engineering LLC d/b/a Skanavi Labs
// SPDX-License-Identifier: Apache-2.0

package org.bloodlang.intellij.semantics

import com.intellij.openapi.progress.ProgressManager
import com.intellij.psi.PsiElement
import com.intellij.psi.PsiFile
import com.intellij.psi.tree.IElementType
import org.bloodlang.intellij.BloodTypes as T
import org.bloodlang.intellij.psi.BloodFile
import org.bloodlang.intellij.psi.BloodNamedElementImpl
import org.bloodlang.intellij.psi.BloodReferenceExprImpl
import org.bloodlang.intellij.resolve.BloodTopLevelDecl

/**
 * Native, read-action-safe type inference for Blood expressions over the
 * expression AST.
 *
 * Values are inferred from expression nodes (`PATH_EXPR`, `LITERAL_EXPR`,
 * `CALL_EXPR`, `FIELD_EXPR`, `CONSTRUCT_EXPR`, control/try/catch nodes, ...).
 * Patterns are typed as a whole by [BloodPatternTyping]. Anything that cannot be inferred degrades to
 * `null`/`Unknown`; the engine never guesses a target from an unrelated
 * same-named declaration.
 */
internal class BloodExpressionInference(private val session: BloodSemanticSession) {

    private val members: BloodMemberResolver get() = session.members
    private val bindings = session.guard.Memo<BloodType?>(null)
    private val expressions = session.guard.Memo<BloodReceiver?>(null)
    private val references = session.guard.Memo<BloodReceiver?>(null)
    private val expectations = session.guard.Memo<List<BloodType>>(emptyList())
    private val constants = session.guard.Memo<BloodType?>(null)
    private val failures = session.guard.Memo<List<BloodType>>(emptyList())
    private val patterns = session.guard.Memo<BloodPatternTyping?>(null)
    private var orderingBindings = false

    // ------------------------------------------------------------------
    // Public API
    // ------------------------------------------------------------------

    /**
     * Receiver of the expression immediately before a postfix `.` token:
     * `FIELD_EXPR` left side, `PATH_EXPR` prefix (`self.x` / `Self.origin`),
     * or legacy flat tokens.
     */
    fun inferReceiverBeforeDot(dot: PsiElement): BloodReceiver? {
        val parent = dot.parent ?: return null
        return when (parent.node?.elementType) {
            T.FIELD_EXPR -> {
                val left = expressionChildren(parent).firstOrNull() ?: return null
                inferExpression(left)
            }
            T.PATH_EXPR -> {
                val segments = pathSegments(parent)
                val before = segments.takeWhile { it.element.textRange.startOffset < dot.textRange.startOffset }
                inferSequence(parent, before, leadingDot = false, isFinalCallee = false)
            }
            else -> null
        }
    }

    /** Receiver of any expression node; the refactorings ask it for types of selections and callees. */
    fun inferReceiverAt(expression: PsiElement): BloodReceiver? = inferExpression(expression)

    fun inferReferenceType(reference: BloodReferenceExprImpl): BloodType? =
        inferReferenceReceiver(reference)?.asValueType()

    fun inferReferenceReceiver(reference: BloodReferenceExprImpl): BloodReceiver? =
        references.get(reference) { computeReferenceReceiver(reference) }

    fun inferBindingType(element: PsiElement): BloodType? {
        inferEarlierBindings(element)
        return bindings.get(element) { computeBindingType(element).takeIf { it != BloodType.Never } }
    }

    /**
     * Infers the bindings [element] depends on, earliest first. A long run of `let x = x + 1`
     * would otherwise recurse once per statement.
     */
    private fun inferEarlierBindings(element: PsiElement) {
        if (orderingBindings || bindings.isCached(element)) return
        orderingBindings = true
        try {
            val visited = hashSetOf(element)
            val pending = ArrayDeque<Pair<PsiElement, Iterator<PsiElement>>>()
            pending.addLast(element to bindingDependencies(element).iterator())
            while (pending.isNotEmpty()) {
                val (binding, dependencies) = pending.last()
                if (dependencies.hasNext()) {
                    val next = dependencies.next()
                    if (visited.add(next) && !bindings.isCached(next)) {
                        pending.addLast(next to bindingDependencies(next).iterator())
                    }
                } else {
                    pending.removeLast()
                    if (binding !== element) inferBindingType(binding)
                }
            }
        } finally {
            orderingBindings = false
        }
    }

    /** Local binders read by the expression that gives [binding] its value. */
    private fun bindingDependencies(binding: PsiElement): List<PsiElement> {
        ProgressManager.checkCanceled()
        val source = bindingSource(binding) ?: return emptyList()
        val result = ArrayList<PsiElement>()
        fun collect(element: PsiElement) {
            when (element.node?.elementType) {
                T.CLOSURE -> return
                T.REFERENCE_EXPR -> session.model.resolveLocal(T.semanticName(element.text), element.textRange.startOffset)
                    ?.let { if (it.kind === T.BINDER) result.add(it.element) }
                else -> element.children.forEach { collect(it) }
            }
        }
        collect(source)
        return result
    }

    private fun bindingSource(binding: PsiElement): PsiElement? {
        val container = patternContainerOf(binding) ?: return null
        val items = significant(container)
        return when (container.node.elementType) {
            T.LET_DECL -> expressionAfterEq(container)
            T.FOR_EXPR -> iterableOfFor(container)
            T.IS_EXPR -> expressionChildren(container).firstOrNull()
            T.MATCH_ARM -> container.parent?.let { matchScrutineeOf(it) }
            T.LOOP_EXPR -> items.dropWhile { it !== binding }.firstOrNull { isExpressionNode(it) }
            else -> null
        }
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

    /**
     * Resolves a leading-dot enum variant reference, or a `FIELD_EXPR` member
     * reference (which BloodResolver routes here when the receiver is an
     * expression node such as `make().x`). Ambiguous expected types return
     * `null` rather than guessing.
     */
    fun resolveLeadingDotVariant(ref: BloodReferenceExprImpl): BloodMemberResolution? {
        val parent = ref.parent ?: return null
        when (parent.node?.elementType) {
            T.FIELD_EXPR -> {
                val left = expressionChildren(parent).firstOrNull() ?: return null
                if (left === ref) return null
                val receiver = inferExpression(left) ?: return null
                val name = T.semanticName(ref.text)
                return members.resolveMember(receiver, name, session.file, session.model, isCalleeInCall(parent))
            }
            T.PATH_EXPR -> {
                val path = parent
                if (isLeadingDotPath(path)) {
                    val expected = inferExpectedTypesAt(path)
                    return resolveVariantOnExpected(expected, T.semanticName(ref.text))
                }
                return null
            }
            T.CONSTRUCT_EXPR -> {
                if (isLeadingDotConstruct(parent)) {
                    val expected = inferExpectedTypesAt(parent)
                    return resolveVariantOnExpected(expected, T.semanticName(ref.text))
                }
                return null
            }
        }
        val expected = inferExpectedTypesAt(ref)
        if (expected.isEmpty()) return null
        return resolveVariantOnExpected(expected, T.semanticName(ref.text))
    }

    private fun resolveVariantOnExpected(expected: List<BloodType>, name: String): BloodMemberResolution? {
        if (expected.isEmpty()) return null
        val hits = ArrayList<BloodMemberResolution>()
        for (type in expected) {
            val hit = members.resolveVariantOnType(type, name) ?: continue
            hits.add(hit)
        }
        if (hits.isEmpty()) return null
        val first = hits[0]
        return if (hits.all { sameVariantResolution(it, first) }) first else null
    }

    private fun sameVariantResolution(a: BloodMemberResolution, b: BloodMemberResolution): Boolean {
        if (a.target !== b.target) return false
        return a.receiver?.asValueType() == b.receiver?.asValueType()
    }

    /** The variant a bare pattern name (`Some(v)`, `None`) stands for; the matched type has first say. */
    fun resolveBarePatternVariant(ref: BloodReferenceExprImpl): BloodMemberResolution? {
        val matched = patternContainerOf(ref)?.let { patternTyping(it) }?.matchedTypes(ref) ?: return null
        return resolveVariantOnExpected(matched, T.semanticName(ref.text))
    }

    fun inferExpectedTypesAt(element: PsiElement): List<BloodType> {
        val result = ArrayList<BloodType>()
        for (type in expectedTypesForElement(element)) {
            if (type != BloodType.Unknown && type !in result) result.add(type)
        }
        return result
    }

    /**
     * Resolves a named field label / shorthand field element (plain label
     * leaf, shorthand `REFERENCE_EXPR`, or pattern shorthand `BINDER`) to its
     * field declaration using the inferred owner type. Returns `null` when the
     * owner is unknown or ambiguous.
     */
    fun resolveFieldLabelTarget(labelElement: PsiElement): PsiElement? {
        val anchor = if (labelElement.parent?.node?.elementType === T.NAME) labelElement.parent else labelElement
        val parent = anchor.parent ?: return null
        val label = fieldLabelText(anchor) ?: return null
        val parentType = parent.node?.elementType ?: return null
        if (parentType === T.STRUCT_LITERAL) {
            val owner = inferConstructOwner(parent) ?: return null
            return fieldTargetForOwner(owner, label)
        }
        if (parentType in PATTERN_CONTAINERS) {
            return patternContainerOf(anchor)?.let { patternTyping(it) }?.fieldTarget(anchor)
        }
        return null
    }

    private fun fieldTargetForOwner(owner: BloodReceiver, label: String): PsiElement? {
        return when (owner) {
            is BloodReceiver.TypeQualifier -> structFieldTarget(owner.type, label)
            is BloodReceiver.Value -> structFieldTarget(owner.type, label)
            is BloodReceiver.Constructor -> {
                val info = owner.info
                val enumDecl = info.enumDecl ?: return null
                members.variantFieldNameElement(enumDecl, info.variantName, label)
            }
            else -> null
        }
    }

    private fun structFieldTarget(type: BloodType, label: String): PsiElement? {
        val struct = members.normalizeAliasType(type) as? BloodType.Resolved ?: return null
        return if (struct.decl.kind === T.STRUCT_DECL) members.findFieldNameElement(struct.decl, label) else null
    }

    private fun fieldLabelText(element: PsiElement): String? {
        val type = element.node?.elementType ?: return null
        return when (type) {
            T.IDENTIFIER -> T.semanticName(element.text)
            T.REFERENCE_EXPR -> T.semanticName(element.text)
            T.NAME -> T.semanticName(element.text.trim()).takeIf { it.isNotEmpty() }
            else -> (element as? BloodNamedElementImpl)?.semanticName ?: BloodMemberNames.nameOf(element)
        }
    }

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
            is BloodReceiver.BuiltinMember -> BloodReceiver.Value(callee.result)
            is BloodReceiver.Value ->
                (members.normalizeAliasType(callee.type) as? BloodType.Function)?.let { BloodReceiver.Value(it.ret) }
            is BloodReceiver.TypeQualifier -> when (val type = callee.type) {
                is BloodType.Resolved -> BloodReceiver.Value(type)
                is BloodType.Builtin -> BloodReceiver.Value(type)
                else -> null
            }
        }
    }

    // ------------------------------------------------------------------
    // AST helpers
    // ------------------------------------------------------------------

    private fun significant(node: PsiElement): List<PsiElement> = BloodPsiNav.significantChildren(node)

    private fun isExpressionNode(element: PsiElement): Boolean =
        element.node?.elementType in EXPRESSION_NODE_TYPES

    private fun expressionChildren(node: PsiElement): List<PsiElement> =
        significant(node).filter { isExpressionNode(it) }

    private fun calleeExpressionOfCall(call: PsiElement): PsiElement? =
        expressionChildren(call).firstOrNull()

    /** Whether [node], possibly parenthesized or with type arguments, is what a call calls. */
    fun isCalleeInCall(node: PsiElement): Boolean {
        var current = node
        var guard = 0
        while (guard++ < 32) {
            val parent = current.parent ?: return false
            when (parent.node?.elementType) {
                T.CALL_EXPR -> return calleeExpressionOfCall(parent) === current
                T.PAREN_EXPR, T.SPLICE_EXPR, T.PINNED_EXPR, T.TYPE_APPLICATION_EXPR, T.MOVE_EXPR -> {
                    if (expressionChildren(parent).firstOrNull() !== current) return false
                    current = parent
                }
                else -> return false
            }
        }
        return false
    }

    private fun literalType(element: PsiElement, type: IElementType): BloodType {
        val text = element.text
        return when (type) {
            T.INTEGER -> {
                val suffix = integerSuffix(text) ?: "u64"
                BloodType.Builtin(suffix)
            }
            T.FLOAT -> {
                val suffix = if (text.endsWith("f32")) "f32" else "f64"
                BloodType.Builtin(suffix)
            }
            T.CHAR -> BloodType.Builtin("char")
            T.STRING_LITERAL, T.RAW_STRING, T.C_STRING -> BloodType.Builtin("str")
            T.BYTE_STRING -> BloodType.Array(BloodType.Builtin("u8"), null)
            T.KEYWORD -> when (element.text) {
                "true", "false" -> BloodType.Builtin("bool")
                else -> BloodType.Unknown
            }
            else -> BloodType.Unknown
        }
    }

    private fun integerSuffix(text: String): String? = INTEGER_SUFFIXES.firstOrNull { text.endsWith(it) }

    // ------------------------------------------------------------------
    // Expression inference
    // ------------------------------------------------------------------

    private fun inferExpression(element: PsiElement): BloodReceiver? =
        expressions.get(element) { computeExpression(element) }

    private fun computeExpression(element: PsiElement): BloodReceiver? {
        val type = element.node?.elementType ?: return null
        return when (type) {
            T.PATH_EXPR -> inferPathExpr(element, null)
            T.LITERAL_EXPR -> inferLiteralExpr(element)
            T.PAREN_EXPR -> expressionChildren(element).firstOrNull()?.let { inferExpression(it) }
            T.TUPLE_EXPR -> inferTupleExpr(element)
            T.LIST_EXPR -> inferListExpr(element)
            T.COMPREHENSION_EXPR -> inferComprehension(element)
            T.UNARY_EXPR -> inferUnary(element)
            T.BINARY_EXPR -> inferBinary(element)
            // Assignment values are not used as value expressions.
            T.ASSIGN_EXPR -> null
            T.RETURN_EXPR, T.BREAK_EXPR, T.CONTINUE_EXPR, T.FAIL_EXPR -> BloodReceiver.Value(BloodType.Never)
            T.RANGE_EXPR -> inferRange(element)
            T.IS_EXPR -> BloodReceiver.Value(BloodType.Builtin("bool"))
            T.FIELD_EXPR -> inferFieldExpr(element)
            T.INDEX_EXPR -> inferIndexExpr(element)
            T.CALL_EXPR -> inferCallExpr(element)
            T.TYPE_APPLICATION_EXPR -> inferTypeApplication(element)
            T.PROPAGATE_EXPR -> inferPropagate(element)
            T.CONSTRUCT_EXPR -> inferConstructExpr(element)
            T.IF_EXPR -> inferIfResult(element)
            T.WHILE_EXPR, T.FOR_EXPR, T.LOOP_EXPR -> inferLoopBreakResult(element)
            T.MATCH_EXPR -> inferMatchResult(element)
            T.TRY_EXPR -> inferTryResult(element)
            T.CATCH_EXPR -> inferCatchResult(element)
            T.BLOCK -> inferBlockResult(element)
            T.SPLICE_EXPR, T.PINNED_EXPR, T.MOVE_EXPR ->
                expressionChildren(element).firstOrNull()?.let { inferExpression(it) }
            T.TAGGED_STRING_EXPR -> inferTaggedString(element)
            T.ASSERT_EXPR -> BloodReceiver.Value(BloodType.Builtin("()"))
            T.PROVIDE_EXPR, T.SCOPE_EXPR, T.WITH_TIMEOUT_EXPR, T.FORK_EXPR -> {
                significant(element).lastOrNull { it.node.elementType === T.BLOCK }?.let { inferBlockResult(it) }
            }
            T.CLOSURE -> inferClosureType(element)
            T.REFERENCE_EXPR -> inferNameReference(element)
            else -> null
        }
    }

    private fun inferLiteralExpr(literal: PsiElement): BloodReceiver {
        val child = significant(literal).firstOrNull() ?: return BloodReceiver.Value(BloodType.Unknown)
        val type = child.node.elementType
        return BloodReceiver.Value(literalType(child, type))
    }

    private fun inferTupleExpr(node: PsiElement): BloodReceiver {
        val elements = expressionChildren(node)
        if (elements.isEmpty()) return BloodReceiver.Value(BloodType.Builtin("()"))
        val types = elements.map { inferExpression(it)?.asValueType() ?: BloodType.Unknown }
        return BloodReceiver.Value(BloodType.Tuple(types))
    }

    private fun inferListExpr(node: PsiElement): BloodReceiver {
        val elements = expressionChildren(node)
        val elementType = elements.firstOrNull()?.let { inferExpression(it)?.asValueType() } ?: BloodType.Unknown
        return BloodReceiver.Value(BloodType.Builtin("Vec", listOf(elementType)))
    }

    private fun inferComprehension(node: PsiElement): BloodReceiver {
        val forNode = significant(node).firstOrNull { it.node.elementType === T.FOR_EXPR }
        val elementExpr = expressionChildren(node).firstOrNull { it !== forNode }
        val elementType = elementExpr?.let { inferExpression(it)?.asValueType() }
            ?: forNode?.let { elementTypeOf(iterableTypeOfFor(it)) }
            ?: BloodType.Unknown
        return BloodReceiver.Value(BloodType.Builtin("Vec", listOf(elementType)))
    }

    private fun inferUnary(node: PsiElement): BloodReceiver? {
        val operand = expressionChildren(node).lastOrNull() ?: return null
        val op = significant(node).firstOrNull { !isExpressionNode(it) }?.text?.trim() ?: ""
        return when (op) {
            "!" -> BloodReceiver.Value(BloodType.Builtin("bool"))
            else -> inferExpression(operand)
        }
    }

    private fun operatorText(node: PsiElement): String =
        significant(node).firstOrNull { !isExpressionNode(it) && it.firstChild == null && it.text.isNotBlank() }
            ?.text?.trim() ?: ""

    private fun inferBinary(node: PsiElement): BloodReceiver? {
        val operands = expressionChildren(node)
        if (operands.size < 2) return null
        val left = inferExpression(operands.first())?.asValueType()
        val right = inferExpression(operands.last())?.asValueType()
        val op = operatorText(node)
        when (op) {
            "==", "!=", "<", "<=", ">", ">=", "&&", "||" ->
                return BloodReceiver.Value(BloodType.Builtin("bool"))
            "??" -> {
                val leftType = left ?: return right?.let { BloodReceiver.Value(it) }
                val unwrapped = unwrapOptionOrResult(leftType)
                return BloodReceiver.Value(unwrapped ?: leftType)
            }
            "<<", ">>" -> return left?.let { BloodReceiver.Value(members.arithmeticType(it)) }
            "+", "-", "*", "/", "%", "&", "|", "^" -> {
                // An unsuffixed literal takes the type of the other operand.
                val typed = listOf(operands.first() to left, operands.last() to right)
                    .let { sides -> sides.filterNot { isUntypedLiteral(it.first) }.ifEmpty { sides } }
                val types = typed.mapNotNull { it.second }
                    .filter { it != BloodType.Unknown && it != BloodType.Never }
                    .map { members.arithmeticType(it) }
                if (types.isEmpty()) return null
                if (types.size == 1) return BloodReceiver.Value(types[0])
                val unified = members.unifyResultTypes(types) ?: return null
                return BloodReceiver.Value(unified)
            }
            else -> {
                val types = listOfNotNull(left, right).filter { it != BloodType.Unknown }
                if (types.size == 1) return BloodReceiver.Value(types[0])
                return types.firstOrNull()?.let { BloodReceiver.Value(it) }
            }
        }
    }

    private fun isUntypedLiteral(expression: PsiElement): Boolean = when (expression.node?.elementType) {
        T.PAREN_EXPR, T.UNARY_EXPR -> expressionChildren(expression).lastOrNull()?.let { isUntypedLiteral(it) } == true
        T.LITERAL_EXPR -> significant(expression).firstOrNull()?.let {
            it.node.elementType === T.CHAR || it.node.elementType === T.INTEGER && integerSuffix(it.text) == null
        } == true
        else -> false
    }

    private fun inferRange(node: PsiElement): BloodReceiver? {
        val operands = expressionChildren(node)
        val left = operands.firstOrNull()?.let { inferExpression(it)?.asValueType() }
        val right = operands.lastOrNull()?.takeIf { it !== operands.firstOrNull() }
            ?.let { inferExpression(it)?.asValueType() }
        val element = left ?: right ?: BloodType.Unknown
        return BloodReceiver.Value(BloodType.Builtin("Range", listOf(element)))
    }

    private fun inferPropagate(node: PsiElement): BloodReceiver? {
        val operand = expressionChildren(node).firstOrNull() ?: return null
        val type = inferExpression(operand)?.asValueType() ?: return null
        val unwrapped = unwrapOptionOrResult(type) ?: type
        return BloodReceiver.Value(unwrapped)
    }

    private fun unwrapOptionOrResult(aliased: BloodType): BloodType? {
        return when (val type = members.normalizeAliasType(aliased)) {
            is BloodType.Builtin -> if (type.name == "Option" || type.name == "Result") type.args.firstOrNull() else null
            is BloodType.Resolved -> {
                val name = type.decl.semanticName
                if (name == "Option" || name == "Result") type.args.firstOrNull() else null
            }
            else -> null
        }
    }

    private fun inferFieldExpr(field: PsiElement): BloodReceiver? {
        val left = expressionChildren(field).firstOrNull() ?: return null
        val receiver = inferExpression(left) ?: return null
        val member = significant(field).firstOrNull {
            val t = it.node.elementType
            t === T.REFERENCE_EXPR || t === T.INTEGER
        } ?: return null
        if (member.node.elementType === T.INTEGER) {
            val index = member.text.trim().toIntOrNull() ?: return null
            val element = tupleElement(receiver, index) ?: return null
            return BloodReceiver.Value(element)
        }
        val name = T.semanticName(member.text)
        return members.resolveMember(receiver, name, session.file, session.model, isCalleeInCall(field))?.receiver
    }

    private fun tupleElement(receiver: BloodReceiver, index: Int): BloodType? {
        val type = receiver.asValueType() ?: return null
        return (members.normalizeAliasType(type) as? BloodType.Tuple)?.elements?.getOrNull(index)
    }

    private fun inferIndexExpr(node: PsiElement): BloodReceiver? {
        val exprs = expressionChildren(node)
        if (exprs.size < 2) return null
        val baseType = inferExpression(exprs.first())?.asValueType()?.let { members.normalizeAliasType(it) } ?: return null
        val indexNode = exprs.last()
        if (indexNode.node.elementType === T.RANGE_EXPR) {
            return when (baseType) {
                is BloodType.Slice, is BloodType.Array -> BloodReceiver.Value(baseType)
                is BloodType.Builtin -> when (baseType.name) {
                    "str", "String", "Substring" -> BloodReceiver.Value(BloodType.Builtin("str"))
                    "Vec" -> BloodReceiver.Value(BloodType.Slice(baseType.args.firstOrNull() ?: BloodType.Unknown))
                    else -> null
                }
                else -> null
            }
        }
        // Only sequences support `[]`; a `Map` is read with `get`.
        val element = when (baseType) {
            is BloodType.Slice -> baseType.element
            is BloodType.Array -> baseType.element
            is BloodType.Builtin -> if (baseType.name in INDEXABLE) baseType.args.firstOrNull() else null
            else -> null
        }
        return element?.let { BloodReceiver.Value(it) }
    }

    private fun inferCallExpr(call: PsiElement): BloodReceiver? {
        val rawCalleeExpr = calleeExpressionOfCall(call) ?: return null
        val directTypeArgs = significant(call).firstOrNull { it.node.elementType === T.TYPE_ARGUMENT_LIST }
        val calleeExpr: PsiElement
        val typeArgs: List<BloodType>
        if (rawCalleeExpr.node?.elementType === T.TYPE_APPLICATION_EXPR) {
            calleeExpr = expressionChildren(rawCalleeExpr).firstOrNull() ?: return null
            val innerList = significant(rawCalleeExpr).firstOrNull { it.node.elementType === T.TYPE_ARGUMENT_LIST }
            typeArgs = if (directTypeArgs != null) {
                parseTypeArgumentList(directTypeArgs, call)
            } else {
                innerList?.let { parseTypeArgumentList(it, call) } ?: emptyList()
            }
        } else {
            calleeExpr = rawCalleeExpr
            typeArgs = directTypeArgs?.let { parseTypeArgumentList(it, call) } ?: emptyList()
        }
        val callee = inferExpression(calleeExpr) ?: return null
        val args = inferCallArgumentTypes(call)
        return applyCallWithTypeArgs(callee, args, typeArgs)
    }

    private fun applyCallWithTypeArgs(
        callee: BloodReceiver,
        argTypes: List<BloodType>,
        typeArgs: List<BloodType>,
    ): BloodReceiver? {
        if (typeArgs.isEmpty()) return applyCall(callee, argTypes)
        return when (callee) {
            is BloodReceiver.FunctionValue -> {
                val returnType = members.callReturnType(callee.callable, argTypes, typeArgs) ?: return null
                BloodReceiver.Value(returnType)
            }
            is BloodReceiver.Constructor -> {
                val built = callee.info.constructedType(argTypes)
                BloodReceiver.Value(built.withArguments(typeArgs))
            }
            is BloodReceiver.BuiltinFunction -> {
                val owner = callee.ownerType.withArguments(typeArgs)
                val result = members.builtinStaticCallResult(owner, callee.name, argTypes) ?: return null
                BloodReceiver.Value(result)
            }
            is BloodReceiver.TypeQualifier -> {
                val type = callee.type.withArguments(typeArgs)
                BloodReceiver.Value(type)
            }
            else -> applyCall(callee, argTypes)
        }
    }

    private fun inferTypeApplication(node: PsiElement): BloodReceiver? {
        val baseExpr = expressionChildren(node).firstOrNull() ?: return null
        val base = inferExpression(baseExpr) ?: return null
        val typeList = significant(node).firstOrNull { it.node.elementType === T.TYPE_ARGUMENT_LIST }
            ?: return base
        val typeArgs = parseTypeArgumentList(typeList, node)
        if (typeArgs.isEmpty()) return base
        return when (base) {
            is BloodReceiver.TypeQualifier -> BloodReceiver.TypeQualifier(base.type.withArguments(typeArgs))
            is BloodReceiver.BuiltinFunction -> BloodReceiver.BuiltinFunction(base.ownerType.withArguments(typeArgs), base.name)
            is BloodReceiver.Value -> BloodReceiver.Value(base.type.withArguments(typeArgs))
            else -> base
        }
    }

    private fun parseTypeArgumentList(list: PsiElement, anchor: PsiElement): List<BloodType> {
        val items = significant(list)
        if (items.size <= 2) return emptyList()
        var start = 0
        if (items.first().node.elementType === T.LT) start = 1
        val regions = ArrayList<Pair<Int, Int>>()
        var partStart = start
        var angle = 0
        var paren = 0
        var bracket = 0
        var i = start
        while (i < items.size) {
            val t = items[i].node.elementType
            when (t) {
                T.LT -> angle++
                T.GT -> if (angle > 0) angle--
                T.SHR -> angle = if (angle >= 2) angle - 2 else 0
                T.LPAREN -> paren++
                T.RPAREN -> if (paren > 0) paren--
                T.LBRACKET -> bracket++
                T.RBRACKET -> if (bracket > 0) bracket--
                T.COMMA -> if (angle == 0 && paren == 0 && bracket == 0) {
                    if (i > partStart) regions.add(partStart to i)
                    partStart = i + 1
                }
            }
            i++
        }
        if (items.size > partStart) regions.add(partStart to items.size)
        val file = list.containingFile as? BloodFile ?: session.file
        val ctx = BloodTypeContext(file, session.snapshot)
        val env = BloodTypeSyntax.typeParamsInScope(list)
        val owner = ownerTypeAt(list)
        val result = ArrayList<BloodType>()
        for ((s, e) in regions) {
            val parsed = BloodTypeSyntax.parseTypeItems(
                items, s, e, ctx, anchor.textRange.startOffset, env, owner,
            )
            if (parsed != null) result.add(parsed)
        }
        return result
    }

    private fun inferTaggedString(tagged: PsiElement): BloodReceiver? {
        val items = significant(tagged)
        val tagExpr = items.firstOrNull { isExpressionNode(it) } ?: return null
        val tagIndex = items.indexOfFirst { it === tagExpr }
        val stringNode = items.subList(tagIndex + 1, items.size).firstOrNull {
            val t = it.node.elementType
            t === T.STRING_LITERAL || t === T.RAW_STRING || t === T.BYTE_STRING || t === T.C_STRING
        } ?: return null
        val tag = inferExpression(tagExpr) ?: return null
        val argumentType = when (stringNode.node.elementType) {
            T.BYTE_STRING -> BloodType.Array(BloodType.Builtin("u8"), null)
            else -> BloodType.Builtin("str")
        }
        return applyCallWithTypeArgs(tag, listOf(argumentType), emptyList())
    }

    private fun inferCallArgumentTypes(call: PsiElement): List<BloodType> {
        val arguments = significant(call).firstOrNull { it.node.elementType === T.ARGUMENT_LIST }
            ?.let { significant(it) }.orEmpty()
        val result = ArrayList<BloodType>()
        for (argument in arguments) {
            if (argument.node.elementType !== T.ARGUMENT) continue
            result.add(expressionChildren(argument).firstOrNull()?.let { inferExpression(it)?.asValueType() } ?: BloodType.Unknown)
        }
        // Labels together fill one options parameter, never a parameter of their own.
        if (arguments.any { it.node.elementType === T.NAMED_ARGUMENT }) result.add(BloodType.Unknown)
        // Trailing closures are direct CALL_EXPR children and occupy argument slots.
        for (child in significant(call)) {
            if (child.node.elementType === T.CLOSURE) result.add(BloodType.Unknown)
        }
        return result
    }

    private fun inferClosureType(closure: PsiElement): BloodReceiver? {
        // Closure parameter types are inferred from explicit annotations only;
        // return type is the body expression type when it can be inferred.
        val body = significant(closure).lastOrNull { isExpressionNode(it) } ?: return null
        val ret = inferExpression(body)?.asValueType() ?: return null
        return BloodReceiver.Value(BloodType.Function(emptyList(), ret))
    }

    private fun inferNameReference(ref: PsiElement): BloodReceiver? {
        val name = T.semanticName(ref.text.trim()).takeIf { it.isNotEmpty() } ?: return null
        val offset = ref.textRange.startOffset
        val local = session.model.resolveLocal(name, offset)
        if (local != null) return receiverForLocal(local.element)
        return BloodLookup.resolvePath(listOf(name), offset, session.file, session.model, session.snapshot)
            ?.let { receiverForTopLevel(it) }
    }

    // ------------------------------------------------------------------
    // Paths / constructors
    // ------------------------------------------------------------------

    private class PathSegment(val element: PsiElement, val name: String?, val index: Int?)

    private fun pathSegments(path: PsiElement): List<PathSegment> {
        val result = ArrayList<PathSegment>()
        for (el in significant(path)) {
            when (val t = el.node.elementType) {
                T.REFERENCE_EXPR -> result.add(PathSegment(el, T.semanticName(el.text), null))
                T.KEYWORD -> if (el.text == "self" || el.text == "Self" || el.text == "_") {
                    result.add(PathSegment(el, el.text, null))
                }
                T.INTEGER -> result.add(PathSegment(el, null, el.text.trim().trimEnd('u', 'l').toIntOrNull()))
                else -> if (t === T.IDENTIFIER && el.firstChild == null) {
                    result.add(PathSegment(el, T.semanticName(el.text), null))
                }
            }
        }
        return result
    }

    private fun isLeadingDotPath(path: PsiElement): Boolean =
        path.node?.elementType === T.PATH_EXPR && significant(path).firstOrNull()?.node?.elementType === T.DOT

    private fun isLeadingDotConstruct(construct: PsiElement): Boolean {
        if (construct.node?.elementType !== T.CONSTRUCT_EXPR) return false
        val first = significant(construct).firstOrNull() ?: return false
        return first.node.elementType === T.DOT
    }

    private fun inferPathExpr(path: PsiElement, stopRef: PsiElement?): BloodReceiver? {
        val segments = pathSegments(path)
        if (segments.isEmpty()) return null
        val leadingDot = isLeadingDotPath(path)
        val used: List<PathSegment>
        var finalCallee = false
        if (stopRef != null) {
            val idx = segments.indexOfFirst { it.element === stopRef }
            if (idx < 0) return null
            used = segments.subList(0, idx + 1)
            finalCallee = idx == segments.lastIndex && isCalleeInCall(path)
        } else {
            used = segments
            finalCallee = isCalleeInCall(path)
        }
        return inferSequence(path, used, leadingDot, finalCallee)
    }

    private fun inferSequence(
        anchor: PsiElement,
        segments: List<PathSegment>,
        leadingDot: Boolean,
        isFinalCallee: Boolean,
    ): BloodReceiver? {
        if (segments.isEmpty()) return null
        if (leadingDot) {
            val first = segments[0]
            val name = first.name ?: return null
            val expected = inferExpectedTypesAt(anchor)
            val resolution = resolveVariantOnExpected(expected, name) ?: return null
            var receiver = resolution.receiver ?: return null
            for (i in 1 until segments.size) {
                receiver = threadSegment(anchor, receiver, segments, i, isFinalCallee) ?: return null
            }
            return receiver
        }
        val first = segments[0]
        var receiver: BloodReceiver? = null
        var nextIndex = 1
        when {
            first.element.node.elementType === T.KEYWORD -> {
                when (first.name) {
                    "self" -> receiver = BloodReceiver.Value(ownerTypeAt(anchor) ?: BloodType.Unknown)
                    "Self" -> receiver = BloodReceiver.TypeQualifier(ownerTypeAt(anchor) ?: BloodType.Unknown)
                    "_" -> receiver = BloodReceiver.Value(BloodType.Unknown)
                    else -> receiver = null
                }
            }
            first.name != null -> {
                val name = first.name
                val offset = first.element.textRange.startOffset
                val local = session.model.resolveLocal(name, offset)
                if (local != null) {
                    receiver = receiverForLocal(local.element)
                } else {
                    val names = segments.map { it.name }.takeWhile { it != null }.filterNotNull()
                    val head = BloodLookup.resolveHead(names, offset, session.file, session.model, session.snapshot)
                    if (head != null) {
                        receiver = receiverForTopLevel(head.decl)
                        nextIndex = head.consumed
                    } else {
                        if (receiver == null && name == "std") {
                            for (k in segments.size - 1 downTo 1) {
                                val segName = segments[k].name ?: continue
                                if (segName in BUILTIN_TYPE_NAMES) {
                                    receiver = BloodReceiver.TypeQualifier(BloodType.Builtin(segName))
                                    nextIndex = k + 1
                                    break
                                }
                            }
                        }
                        if (receiver == null && name in BUILTIN_TYPE_NAMES) {
                            receiver = BloodReceiver.TypeQualifier(BloodType.Builtin(name))
                        }
                    }
                }
            }
            first.index != null -> return null
        }
        if (receiver == null) return null
        for (i in nextIndex until segments.size) {
            receiver = threadSegment(anchor, receiver!!, segments, i, isFinalCallee) ?: return null
        }
        return receiver
    }

    private fun threadSegment(
        anchor: PsiElement,
        receiver: BloodReceiver,
        segments: List<PathSegment>,
        index: Int,
        isFinalCallee: Boolean,
    ): BloodReceiver? {
        val seg = segments[index]
        if (seg.index != null) {
            val element = tupleElement(receiver, seg.index) ?: return null
            return BloodReceiver.Value(element)
        }
        val name = seg.name ?: return null
        val isCall = index == segments.lastIndex && isFinalCallee
        val resolution = members.resolveMember(receiver, name, session.file, session.model, isCall) ?: return null
        return resolution.receiver
    }

    private fun inferConstructExpr(construct: PsiElement): BloodReceiver? {
        val literal = significant(construct).firstOrNull { it.node.elementType === T.STRUCT_LITERAL }
        val head = inferConstructHead(construct)
        if (head == null) {
            if (isLeadingDotConstruct(construct)) return null
            // `.{ ... }` / `{ ... }` shorthand with an expected owner type.
            val expected = inferExpectedTypesAt(construct)
            if (expected.size == 1) {
                val type = expected[0]
                return when (type) {
                    is BloodType.Resolved -> BloodReceiver.Value(type)
                    is BloodType.Builtin -> BloodReceiver.Value(type)
                    else -> null
                }
            }
            return null
        }
        if (literal == null) return head
        val fieldTypes = inferStructLiteralFields(literal)
        return when (head) {
            is BloodReceiver.TypeQualifier -> when (val type = members.normalizeAliasType(head.type)) {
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
                            val fieldList = significant(decl).firstOrNull { it.node.elementType === T.FIELD_LIST }
                            if (fieldList != null) {
                                for (field in significant(fieldList)) {
                                    if (field.node.elementType !== T.FIELD_DECL) continue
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
            is BloodReceiver.Constructor -> BloodReceiver.Value(head.info.constructedTypeWithFields(fieldTypes))
            is BloodReceiver.Value -> BloodReceiver.Value(head.type)
            else -> null
        }
    }

    private fun inferConstructHead(construct: PsiElement): BloodReceiver? {
        val children = significant(construct)
        val literalIdx = children.indexOfFirst { it.node.elementType === T.STRUCT_LITERAL }
        val head = if (literalIdx >= 0) children.subList(0, literalIdx) else children
        if (head.isEmpty()) return null
        if (isLeadingDotConstruct(construct)) {
            val name = head.lastOrNull { it.node.elementType === T.REFERENCE_EXPR }
                ?.let { T.semanticName(it.text) } ?: return null
            val expected = inferExpectedTypesAt(construct)
            val resolution = resolveVariantOnExpected(expected, name) ?: return null
            return resolution.receiver
        }
        // Generic construct head: `Box<Point> { ... }` owns a TYPE_APPLICATION_EXPR
        // (or other expression qualifier) instead of flat direct reference children.
        val headExpr = head.firstOrNull { isExpressionNode(it) }
        if (headExpr != null) {
            inferExpression(headExpr)?.let { return it }
        }
        val segments = ArrayList<PathSegment>()
        for (el in head) {
            when (val t = el.node.elementType) {
                T.REFERENCE_EXPR -> segments.add(PathSegment(el, T.semanticName(el.text), null))
                T.KEYWORD -> if (el.text == "self" || el.text == "Self") {
                    segments.add(PathSegment(el, el.text, null))
                }
                T.INTEGER -> segments.add(PathSegment(el, null, el.text.trim().toIntOrNull()))
                else -> {}
            }
        }
        if (segments.isEmpty()) return null
        return inferSequence(construct, segments, leadingDot = false, isFinalCallee = false)
    }

    private fun inferConstructOwner(literal: PsiElement): BloodReceiver? {
        val parent = literal.parent ?: return null
        if (parent.node?.elementType === T.CONSTRUCT_EXPR) return inferConstructHead(parent)
        val expected = inferExpectedTypesAt(literal)
        if (expected.size == 1) {
            return when (val t = expected[0]) {
                is BloodType.Resolved -> BloodReceiver.TypeQualifier(t)
                is BloodType.Builtin -> BloodReceiver.TypeQualifier(t)
                else -> null
            }
        }
        return null
    }

    private fun inferStructLiteralFields(literal: PsiElement): Map<String, BloodType> {
        val items = significant(literal)
        val result = LinkedHashMap<String, BloodType>()
        var i = 0
        while (i < items.size) {
            val el = items[i]
            val type = el.node.elementType
            when {
                type === T.IDENTIFIER && el.firstChild == null -> {
                    // Explicit entry: `label : value` or `label = value`.
                    var j = i + 1
                    if (j < items.size) {
                        val sep = items[j].node.elementType
                        if (sep === T.COLON || sep === T.EQ) {
                            j++
                            if (j < items.size) {
                                val value = items[j]
                                if (isExpressionNode(value)) {
                                    val valueType = inferExpression(value)?.asValueType()
                                    if (valueType != null) result[T.semanticName(el.text)] = valueType
                                    i = j
                                }
                            }
                        }
                    }
                }
                type === T.REFERENCE_EXPR -> {
                    val valueType = inferReferenceReceiver(el as BloodReferenceExprImpl)?.asValueType()
                    if (valueType != null) result[T.semanticName(el.text)] = valueType
                }
            }
            i++
        }
        return result
    }

    // ------------------------------------------------------------------
    // Control flow and compound expressions
    // ------------------------------------------------------------------

    private fun inferIfResult(ifNode: PsiElement): BloodReceiver? {
        val items = significant(ifNode)
        val elseIdx = items.indexOfFirst { it.node.elementType === T.KEYWORD && it.text == "else" }
        val limit = if (elseIdx >= 0) elseIdx else items.size
        val thenBlock = items.subList(1, limit).firstOrNull { it.node.elementType === T.BLOCK } ?: return null
        if (elseIdx < 0 || elseIdx + 1 >= items.size) return null
        val elseNode = items[elseIdx + 1]
        if (!isExpressionNode(elseNode)) return null
        val thenType = inferExpression(thenBlock)?.asValueType() ?: return null
        val elseType = inferExpression(elseNode)?.asValueType() ?: return null
        val unified = members.unifyResultTypes(listOf(thenType, elseType)) ?: return null
        return BloodReceiver.Value(unified)
    }

    private fun inferBlockResult(block: PsiElement): BloodReceiver? {
        val items = significant(block)
        var last = items.size - 1
        while (last >= 0) {
            val t = items[last].node.elementType
            if (t === T.RBRACE || t === T.SEMICOLON || t === T.WHITE_SPACE) last-- else break
        }
        if (last < 0) return null
        val lastEl = items[last]
        val t = lastEl.node.elementType
        if (t === T.LBRACE || t === T.LET_DECL || t === T.ASSERT_EXPR || t === T.DEFER_EXPR || t === T.ERRDEFER_EXPR) return null
        if (!isExpressionNode(lastEl)) return null
        return inferExpression(lastEl)
    }

    private fun inferLoopBreakResult(loopNode: PsiElement): BloodReceiver? {
        val breaks = ArrayList<PsiElement>()
        collectBreaks(loopNode, loopNode, breaks)
        if (breaks.isEmpty()) {
            // A `loop` ends only by `break`; other loops run to the end of their input.
            return if (loopNode.node.elementType === T.LOOP_EXPR) BloodReceiver.Value(BloodType.Never) else null
        }
        val types = ArrayList<BloodType>()
        for (b in breaks) {
            val value = expressionChildren(b).firstOrNull()
            val type = if (value != null) {
                inferExpression(value)?.asValueType() ?: return null
            } else {
                BloodType.Builtin("()")
            }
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
            if (type === T.BREAK_EXPR) {
                out.add(el)
            } else {
                collectBreaks(el, root, out)
            }
            child = child.nextSibling
        }
    }

    private fun inferMatchResult(matchNode: PsiElement): BloodReceiver? {
        val arms = significant(matchNode).filter { it.node.elementType === T.MATCH_ARM }
        if (arms.isEmpty()) return null
        val armTypes = ArrayList<BloodType>()
        for (arm in arms) {
            val armType = armResultType(arm)
            if (armType == null || armType == BloodType.Unknown) return null
            armTypes.add(armType)
        }
        val unified = members.unifyResultTypes(armTypes) ?: return null
        return BloodReceiver.Value(unified)
    }

    private fun inferTryResult(tryNode: PsiElement): BloodReceiver? {
        val items = significant(tryNode)
        val tryBlock = items.firstOrNull { it.node.elementType === T.BLOCK } ?: return null
        val bodyType = inferExpression(tryBlock)?.asValueType() ?: return null
        val arms = items.filter { it.node.elementType === T.CATCH_ARM }
        if (arms.isEmpty()) return BloodReceiver.Value(bodyType)
        val types = ArrayList<BloodType>()
        types.add(bodyType)
        for (arm in arms) {
            types.add(armResultType(arm) ?: return null)
        }
        val unified = members.unifyResultTypes(types) ?: return null
        return BloodReceiver.Value(unified)
    }

    private fun inferCatchResult(catchNode: PsiElement): BloodReceiver? {
        val items = significant(catchNode)
        val left = items.firstOrNull { isExpressionNode(it) } ?: return null
        val leftType = inferExpression(left)?.asValueType() ?: return null
        val arms = items.filter { it.node.elementType === T.CATCH_ARM }
        if (arms.isEmpty()) return BloodReceiver.Value(leftType)
        val types = ArrayList<BloodType>()
        types.add(leftType)
        for (arm in arms) {
            types.add(armResultType(arm) ?: return null)
        }
        val unified = members.unifyResultTypes(types) ?: return null
        return BloodReceiver.Value(unified)
    }

    private fun armResultType(arm: PsiElement): BloodType? {
        // `_ => ?` passes the failure on.
        val body = significant(arm).dropWhile { it.node.elementType !== T.FAT_ARROW }.drop(1)
        if (body.firstOrNull { it.textLength > 0 }?.text == "?") return BloodType.Never
        return matchArmBody(arm)?.let { inferExpression(it)?.asValueType() }
    }

    private fun matchArmBody(arm: PsiElement): PsiElement? {
        val items = significant(arm)
        val arrow = items.indexOfFirst { it.node.elementType === T.FAT_ARROW }
        if (arrow < 0) return null
        for (i in arrow + 1 until items.size) {
            if (isExpressionNode(items[i])) return items[i]
        }
        return null
    }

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
        val container = patternContainerOf(binder) ?: return null
        return when (container.node.elementType) {
            T.LOOP_EXPR -> loopBinderType(binder, container)
            T.CLOSURE -> closureBinderType(binder, container)
            else -> patternTyping(container)?.binderTypes(binder)?.let { members.unifyResultTypes(it) }
        }
    }

    /** The construct whose pattern (or binder list) directly holds [element], if any. */
    private fun patternContainerOf(element: PsiElement): PsiElement? {
        var container = element.parent
        while (container != null && container.node?.elementType === T.PATTERN) container = container.parent
        val type = container?.node?.elementType
        return container.takeIf { type in PATTERN_CONTAINERS || type === T.LOOP_EXPR || type === T.CLOSURE }
    }

    private fun patternTyping(container: PsiElement): BloodPatternTyping? = patterns.get(container) {
        val items = patternItems(container)
        if (items.isEmpty()) {
            null
        } else {
            BloodPatternTyping.Walker(items, members, BloodPatternTyping()).walk(matchedTypes(container))
        }
    }

    /** The items of [container] that spell its pattern, without annotation, guard or value. */
    private fun patternItems(container: PsiElement): List<PsiElement> {
        val items = significant(container)
        return when (container.node.elementType) {
            T.MATCH_ARM, T.CATCH_ARM -> items.takeWhile {
                it.node.elementType !== T.FAT_ARROW && !(it.node.elementType === T.KEYWORD && it.text == "if")
            }
            T.IS_EXPR -> items.drop(indexOfWord(items, "is").takeIf { it >= 0 }?.plus(1) ?: items.size)
            T.LET_DECL -> beforeColon(items.takeWhile { it.node.elementType !== T.EQ })
            T.PARAM -> beforeColon(items)
            T.FOR_EXPR -> beforeColon(items.take(indexOfWord(items, "in").coerceAtLeast(0)))
            else -> emptyList()
        }
    }

    private fun beforeColon(items: List<PsiElement>): List<PsiElement> {
        val colon = topLevelColon(items)
        return if (colon >= 0) items.subList(0, colon) else items
    }

    private fun indexOfWord(items: List<PsiElement>, word: String): Int =
        items.indexOfFirst { it.node.elementType === T.CONTEXTUAL_KEYWORD && it.text.trim() == word }

    /** The types the pattern of [container] is matched against. */
    private fun matchedTypes(container: PsiElement): List<BloodType> {
        val items = significant(container)
        return when (container.node.elementType) {
            T.MATCH_ARM -> listOfNotNull(container.parent?.let { matchScrutineeOf(it) }?.let { inferExpression(it)?.asValueType() })
            T.CATCH_ARM -> container.parent?.let { tryFailureTypesForCatch(it) }.orEmpty()
            T.IS_EXPR -> listOfNotNull(expressionChildren(container).firstOrNull()?.let { inferExpression(it)?.asValueType() })
            T.LET_DECL -> listOfNotNull(
                annotationType(items.takeWhile { it.node.elementType !== T.EQ }, container)
                    ?: expressionAfterEq(container)?.let { inferExpression(it)?.asValueType() },
            )
            T.PARAM -> listOfNotNull(annotationType(items, container))
            T.FOR_EXPR -> listOfNotNull(
                annotationType(items.take(indexOfWord(items, "in").coerceAtLeast(0)), container)
                    ?: elementTypeOf(iterableTypeOfFor(container)),
            )
            else -> emptyList()
        }
    }

    /** The type after the top-level `:` of [items], if one is written. */
    private fun annotationType(items: List<PsiElement>, container: PsiElement): BloodType? {
        val colon = topLevelColon(items)
        return if (colon >= 0) parseLocalType(items, colon + 1, items.size, container) else null
    }

    private fun expressionAfterEq(letNode: PsiElement): PsiElement? {
        val items = significant(letNode)
        val eq = items.indexOfFirst { it.node.elementType === T.EQ && it.firstChild == null }
        if (eq < 0) return null
        for (i in eq + 1 until items.size) {
            val el = items[i]
            val t = el.node.elementType
            if (t === T.KEYWORD && el.text == "else") return null
            if (t === T.BLOCK && i > eq + 1) return null
            if (isExpressionNode(el)) return el
        }
        return null
    }

    private fun parseLocalType(items: List<PsiElement>, start: Int, end: Int, container: PsiElement): BloodType? {
        val file = container.containingFile as? BloodFile ?: return null
        val ctx = BloodTypeContext(file, session.snapshot)
        val env = BloodTypeSyntax.typeParamsInScope(container)
        val owner = ownerTypeAt(container)
        return BloodTypeSyntax.parseTypeItems(items, start, end, ctx, container.textRange.startOffset, env, owner)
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

    private fun iterableOfFor(forNode: PsiElement): PsiElement? {
        val items = significant(forNode)
        val inIdx = indexOfWord(items, "in")
        return if (inIdx < 0) null else items.drop(inIdx + 1).firstOrNull { isExpressionNode(it) }
    }

    private fun iterableTypeOfFor(forNode: PsiElement): BloodType? =
        iterableOfFor(forNode)?.let { inferExpression(it)?.asValueType() }

    private fun loopBinderType(binder: PsiElement, loopNode: PsiElement): BloodType? {
        val items = significant(loopNode)
        val binderIdx = items.indexOfFirst { it === binder }
        if (binderIdx < 0) return null
        val next = items.getOrNull(binderIdx + 1)
        if (next != null && next.node.elementType === T.COLON) {
            var end = binderIdx + 2
            while (end < items.size) {
                val t = items[end].node.elementType
                if (t === T.EQ || t === T.COMMA || t === T.RPAREN || t === T.BLOCK) break
                end++
            }
            val type = parseLocalType(items, binderIdx + 2, end, loopNode)
            if (type != null) return type
        }
        for (i in binderIdx + 1 until items.size) {
            val el = items[i]
            val t = el.node.elementType
            if (t === T.EQ) {
                val init = items.subList(i + 1, items.size).firstOrNull { isExpressionNode(it) }
                return init?.let { inferExpression(it)?.asValueType() }
            }
            if (t === T.COMMA || t === T.RPAREN || t === T.BLOCK) break
        }
        return null
    }

    private fun closureBinderType(binder: PsiElement, closure: PsiElement): BloodType? {
        val items = significant(closure)
        val binderIdx = items.indexOfFirst { it === binder }
        if (binderIdx < 0) return null
        if (binderIdx + 1 < items.size && items[binderIdx + 1].node.elementType === T.COLON) {
            var end = binderIdx + 2
            while (end < items.size) {
                val t = items[end].node.elementType
                if (t === T.COMMA || t === T.FAT_ARROW || t === T.RPAREN) break
                end++
            }
            return parseLocalType(items, binderIdx + 2, end, closure)
        }
        return null
    }

    private fun matchScrutineeOf(matchNode: PsiElement): PsiElement? {
        if (matchNode.node?.elementType !== T.MATCH_EXPR) return null
        return significant(matchNode).takeWhile { it.node.elementType !== T.LBRACE }.firstOrNull { isExpressionNode(it) }
    }

    /** The item type a `for` over [type] binds. */
    private fun elementTypeOf(type: BloodType?): BloodType? = when (val source = type?.let { members.normalizeAliasType(it) }) {
        is BloodType.Slice -> source.element
        is BloodType.Array -> source.element
        is BloodType.Builtin -> when (source.name) {
            "Vec", "Range" -> source.args.firstOrNull()
            "Chars" -> BloodType.Builtin("char")
            else -> null
        }
        else -> null
    }

    // ------------------------------------------------------------------
    // Expected types / leading-dot variants
    // ------------------------------------------------------------------

    private fun expectedTypesForElement(element: PsiElement): List<BloodType> {
        patternContainerOf(element)?.let { patternTyping(it) }?.matchedTypes(element)?.let { return it }
        val anchor = expectedAnchor(element)
        return expectedTypesForAnchor(anchor)
    }

    private fun expectedAnchor(element: PsiElement): PsiElement {
        var anchor = element
        var guard = 0
        while (guard++ < 64) {
            val parent = anchor.parent ?: break
            val pt = parent.node?.elementType
            when (pt) {
                T.PATH_EXPR -> {
                    if (isLeadingDotPath(parent) && anchor.node.elementType === T.REFERENCE_EXPR) {
                        anchor = parent
                        continue
                    }
                    break
                }
                T.CONSTRUCT_EXPR -> {
                    if (isLeadingDotConstruct(parent) && anchor.textRange.startOffset <= parent.textRange.endOffset) {
                        val literal = significant(parent).firstOrNull { it.node.elementType === T.STRUCT_LITERAL }
                        if (literal == null || anchor.textRange.startOffset < literal.textRange.startOffset) {
                            anchor = parent
                            continue
                        }
                    }
                    break
                }
                T.PAREN_EXPR, T.SPLICE_EXPR, T.PINNED_EXPR, T.TYPE_APPLICATION_EXPR, T.MOVE_EXPR -> {
                    if (expressionChildren(parent).firstOrNull() === anchor) {
                        anchor = parent
                        continue
                    }
                    break
                }
                T.CALL_EXPR -> {
                    if (calleeExpressionOfCall(parent) === anchor) {
                        anchor = parent
                        continue
                    }
                    break
                }
                else -> break
            }
        }
        return anchor
    }

    private fun expectedTypesForAnchor(anchor: PsiElement): List<BloodType> {
        return expectations.get(anchor) { computeExpectedTypesForAnchor(anchor) }
    }

    private fun computeExpectedTypesForAnchor(anchor: PsiElement): List<BloodType> {
        val parent = anchor.parent ?: return emptyList()
        val parentType = parent.node?.elementType ?: return emptyList()
        return when (parentType) {
            T.PAREN_EXPR -> if (expressionChildren(parent).firstOrNull() === anchor) {
                expectedTypesForAnchor(parent)
            } else {
                emptyList()
            }
            T.RETURN_EXPR -> {
                val callable = enclosingCallable(parent) ?: return emptyList()
                listOfNotNull(callableReturnType(callable))
            }
            T.FAIL_EXPR -> {
                val callable = enclosingCallable(parent) ?: return emptyList()
                callableFailsTypes(callable)
            }
            T.BREAK_EXPR -> {
                val loop = enclosingLoop(parent) ?: return emptyList()
                expectedTypesForAnchor(loop)
            }
            T.ARGUMENT, T.NAMED_ARGUMENT -> {
                val expected = expectedCallArgumentType(anchor, parent)
                if (expected != null) listOf(expected) else emptyList()
            }
            T.BINARY_EXPR -> expectedOperandType(parent, anchor)
            T.LIST_EXPR, T.COMPREHENSION_EXPR ->
                if (anchor === expressionChildren(parent).firstOrNull() || parentType === T.LIST_EXPR) {
                    expectedTypesForAnchor(parent).mapNotNull { collectionElementType(it) }
                } else {
                    emptyList()
                }
            T.TUPLE_EXPR -> {
                val index = expressionChildren(parent).indexOfFirst { it === anchor }
                expectedTypesForAnchor(parent).mapNotNull { tupleElement(BloodReceiver.Value(it), index) }
            }
            T.CONST_DECL, T.FIELD_DECL -> listOfNotNull(declaredTypeOfDefault(parent, anchor))
            T.PARAM_LIST -> listOfNotNull(declaredTypeOfParameterDefault(parent, anchor))
            T.CLOSURE -> expectedTypesForAnchor(parent).mapNotNull {
                (members.normalizeAliasType(it) as? BloodType.Function)?.ret
            }
            T.CALL_EXPR -> if (anchor.node.elementType === T.CLOSURE) {
                listOfNotNull(expectedTrailingClosureType(anchor, parent))
            } else {
                emptyList()
            }
            T.FN_DECL, T.OP_DECL ->
                if (anchor.node.elementType === T.BLOCK) listOfNotNull(callableReturnType(parent)) else emptyList()
            T.TRY_EXPR, T.PROVIDE_EXPR, T.SCOPE_EXPR ->
                if (anchor.node.elementType === T.BLOCK) expectedTypesForAnchor(parent) else emptyList()
            T.CATCH_EXPR ->
                if (expressionChildren(parent).firstOrNull() === anchor) expectedTypesForAnchor(parent) else emptyList()
            T.ASSIGN_EXPR -> {
                val exprs = expressionChildren(parent)
                if (exprs.size >= 2 && anchor === exprs.last()) {
                    val leftType = inferExpression(exprs.first())?.asValueType()
                    if (leftType != null) listOf(leftType) else emptyList()
                } else {
                    emptyList()
                }
            }
            T.STRUCT_LITERAL -> {
                val fieldType = expectedStructLiteralFieldType(anchor, parent)
                if (fieldType != null) listOf(fieldType) else emptyList()
            }
            T.LET_DECL -> {
                if (expressionAfterEq(parent) === anchor) {
                    val pattern = significant(parent).takeWhile { it.node.elementType !== T.EQ }
                    listOfNotNull(annotationType(pattern, parent))
                } else {
                    emptyList()
                }
            }
            T.BLOCK -> {
                if (isTailExpressionOfBlock(parent, anchor)) expectedTypesForAnchor(parent) else emptyList()
            }
            T.IF_EXPR -> {
                val isBranch = anchor.node.elementType === T.BLOCK || ifElseExpression(parent) === anchor
                if (isBranch) expectedTypesForAnchor(parent) else emptyList()
            }
            T.MATCH_ARM -> {
                if (isAfterFatArrow(parent, anchor)) {
                    val match = parent.parent
                    if (match != null && match.node?.elementType === T.MATCH_EXPR) expectedTypesForAnchor(match)
                    else emptyList()
                } else {
                    emptyList()
                }
            }
            T.CATCH_ARM -> {
                if (isAfterFatArrow(parent, anchor)) {
                    val catchNode = parent.parent
                    if (catchNode != null) expectedTypesForAnchor(catchNode) else emptyList()
                } else {
                    emptyList()
                }
            }
            else -> emptyList()
        }
    }

    /** The left operand of a comparison types the right one; the right of `??` replaces the unwrapped left. */
    private fun expectedOperandType(binary: PsiElement, anchor: PsiElement): List<BloodType> {
        val operands = expressionChildren(binary)
        if (operands.size < 2 || operands.last() !== anchor) return emptyList()
        val left = inferExpression(operands.first())?.asValueType()
        return when (operatorText(binary)) {
            "==", "!=", "<", "<=", ">", ">=" -> listOfNotNull(left)
            "??" -> left?.let { unwrapOptionOrResult(it) }?.let { listOf(it) } ?: expectedTypesForAnchor(binary)
            else -> emptyList()
        }
    }

    private fun collectionElementType(type: BloodType): BloodType? = when (val collection = members.normalizeAliasType(type)) {
        is BloodType.Slice -> collection.element
        is BloodType.Array -> collection.element
        is BloodType.Builtin -> if (collection.name == "Vec" || collection.name == "Set") collection.args.firstOrNull() else null
        else -> null
    }

    /** The written type of a `const` or field whose value or default is [value]. */
    private fun declaredTypeOfDefault(declaration: PsiElement, value: PsiElement): BloodType? {
        val items = significant(declaration)
        val eq = items.indexOfFirst { it.node.elementType === T.EQ }
        if (eq < 0 || items.indexOfFirst { it === value } < eq) return null
        return annotationType(items.take(eq), declaration)
    }

    /** Defaults are siblings of their `PARAM` in the parameter list. */
    private fun declaredTypeOfParameterDefault(list: PsiElement, value: PsiElement): BloodType? {
        val items = significant(list)
        val index = items.indexOfFirst { it === value }
        if (index < 2 || items[index - 1].node.elementType !== T.EQ) return null
        val param = items[index - 2]
        return if (param.node.elementType === T.PARAM) paramBinderType(param) else null
    }

    private fun expectedTrailingClosureType(closure: PsiElement, call: PsiElement): BloodType? {
        val callee = calleeExpressionOfCall(call)?.let { inferExpression(it) } ?: return null
        val closures = significant(call).filter { it.node.elementType === T.CLOSURE }
        val index = inferCallArgumentTypes(call).size - closures.size + closures.indexOfFirst { it === closure }
        return members.expectedArgumentType(callee, index)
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

    private fun enclosingLoop(element: PsiElement): PsiElement? {
        var current: PsiElement? = element.parent
        while (current != null && current !is PsiFile) {
            val kind = current.node?.elementType
            if (kind === T.LOOP_EXPR || kind === T.WHILE_EXPR || kind === T.FOR_EXPR) return current
            current = current.parent
        }
        return null
    }

    private fun isTailExpressionOfBlock(block: PsiElement, element: PsiElement): Boolean {
        val items = significant(block)
        var last = items.size - 1
        while (last >= 0) {
            val t = items[last].node.elementType
            if (t === T.RBRACE || t === T.SEMICOLON || t === T.WHITE_SPACE) last-- else break
        }
        return last >= 0 && items[last] === element
    }

    private fun ifElseExpression(ifNode: PsiElement): PsiElement? {
        val items = significant(ifNode)
        val elseIdx = items.indexOfFirst { it.node.elementType === T.KEYWORD && it.text == "else" }
        if (elseIdx < 0) return null
        for (i in elseIdx + 1 until items.size) {
            if (isExpressionNode(items[i])) return items[i]
        }
        return null
    }

    private fun isAfterFatArrow(arm: PsiElement, anchor: PsiElement): Boolean {
        val items = significant(arm)
        val arrow = items.indexOfFirst { it.node.elementType === T.FAT_ARROW }
        if (arrow < 0) return false
        for (i in arrow + 1 until items.size) {
            if (isExpressionNode(items[i])) return items[i] === anchor
        }
        return false
    }

    private fun expectedStructLiteralFieldType(anchor: PsiElement, literal: PsiElement): BloodType? {
        val items = significant(literal)
        val idx = items.indexOfFirst { it === anchor }
        if (idx <= 0) return null
        val sep = items[idx - 1]
        if (sep.node.elementType !== T.COLON && sep.node.elementType !== T.EQ) return null
        if (idx < 2) return null
        val labelEl = items[idx - 2]
        val label = when {
            labelEl.node.elementType === T.IDENTIFIER && labelEl.firstChild == null -> T.semanticName(labelEl.text)
            labelEl.node.elementType === T.REFERENCE_EXPR -> T.semanticName(labelEl.text)
            else -> null
        } ?: return null
        val owner = inferConstructOwner(literal) ?: return null
        return fieldTypeForOwner(owner, label)
    }

    private fun fieldTypeForOwner(owner: BloodReceiver, label: String): BloodType? {
        return when (owner) {
            is BloodReceiver.TypeQualifier -> members.structFieldType(owner.type, label)
            is BloodReceiver.Value -> members.structFieldType(owner.type, label)
            is BloodReceiver.Constructor -> members.substituteConstructorField(owner.info, owner.info.namedFieldTypes[label])
            else -> null
        }
    }

    private fun expectedCallArgumentType(anchor: PsiElement, argNode: PsiElement): BloodType? {
        val argList = argNode.parent ?: return null
        if (argList.node?.elementType !== T.ARGUMENT_LIST) return null
        val call = argList.parent ?: return null
        if (call.node?.elementType !== T.CALL_EXPR) return null
        val calleeExpr = calleeExpressionOfCall(call) ?: return null
        val callee = inferExpression(calleeExpr) ?: return null
        val positional = significant(argList).filter { it.node.elementType === T.ARGUMENT }
        if (argNode.node.elementType === T.NAMED_ARGUMENT) {
            val label = namedArgumentLabel(argNode) ?: return null
            return members.expectedLabelledArgumentType(callee, label, positional.size)
        }
        return members.expectedArgumentType(callee, positional.indexOfFirst { it === argNode })
    }

    private fun namedArgumentLabel(arg: PsiElement): String? {
        for (el in significant(arg)) {
            val t = el.node.elementType
            if (t === T.IDENTIFIER && el.firstChild == null) return T.semanticName(el.text)
            if (t === T.COLON || t === T.EQ) break
        }
        return null
    }

    // ------------------------------------------------------------------
    // Reference receivers
    // ------------------------------------------------------------------

    private fun computeReferenceReceiver(reference: BloodReferenceExprImpl): BloodReceiver? {
        val parent = reference.parent ?: return null
        return when (parent.node?.elementType) {
            T.PATH_EXPR -> inferPathExpr(parent, reference)
            T.FIELD_EXPR -> {
                val left = expressionChildren(parent).firstOrNull() ?: return null
                if (left === reference) return null
                val receiver = inferExpression(left) ?: return null
                val name = T.semanticName(reference.text)
                members.resolveMember(receiver, name, session.file, session.model, isCalleeInCall(parent))?.receiver
            }
            T.STRUCT_LITERAL, T.STRING_HOLE -> inferNameReference(reference)
            T.CONSTRUCT_EXPR -> {
                if (isLeadingDotConstruct(parent)) {
                    val expected = inferExpectedTypesAt(parent)
                    resolveVariantOnExpected(expected, T.semanticName(reference.text))?.receiver
                } else {
                    null
                }
            }
            else -> null
        }
    }

    // ------------------------------------------------------------------
    // Catch failure types
    // ------------------------------------------------------------------

    private fun tryFailureTypesForCatch(catchNode: PsiElement): List<BloodType> {
        return failures.get(catchNode) { computeFailureTypes(catchNode) }
    }

    private fun computeFailureTypes(catchNode: PsiElement): List<BloodType> {
        val result = ArrayList<BloodType>()
        val items = significant(catchNode)
        val catchType = catchNode.node?.elementType
        if (catchType === T.TRY_EXPR) {
            val tryBlock = items.firstOrNull { it.node.elementType === T.BLOCK } ?: return emptyList()
            collectFailuresInRegion(tryBlock, tryBlock, catchNode, result)
        } else if (catchType === T.CATCH_EXPR) {
            val left = items.firstOrNull { isExpressionNode(it) } ?: return emptyList()
            collectFailuresInRegion(left, left, catchNode, result)
        }
        return result.fold(emptyList()) { known, type -> if (type in known) known else known + type }
    }

    private fun collectFailuresInRegion(
        regionRoot: PsiElement,
        tryRegion: PsiElement,
        catchNode: PsiElement,
        out: MutableList<BloodType>,
    ) {
        val calls = ArrayList<PsiElement>()
        collectCalls(regionRoot, calls)
        val finalExpr = tailExpression(regionRoot)
        for (call in calls) {
            val calleeExpr = calleeExpressionOfCall(call) ?: continue
            val receiver = inferExpression(calleeExpr) ?: continue
            if (receiver !is BloodReceiver.FunctionValue) continue
            val callable = receiver.callable
            val fails = members.failsTypesOf(
                callable.declaration, callable.file, callable.fixedEnv, callable.ownerType,
            )
            out.addAll(fails)
            val propagated = isCallPropagated(call) ||
                (catchNode.node?.elementType === T.CATCH_EXPR && call === catchNodeLeftExpr(catchNode)) ||
                isTailCall(call, regionRoot, finalExpr)
            if (propagated) {
                val returnType = members.callReturnType(callable, emptyList())
                resultErrorTypes(returnType).forEach { out.add(it) }
            }
        }
    }

    private fun collectCalls(node: PsiElement, out: MutableList<PsiElement>) {
        val type = node.node?.elementType
        if (type === T.CLOSURE || type === T.CATCH_ARM || type === T.CATCH_EXPR) return
        if (type === T.CALL_EXPR) out.add(node)
        var child = node.firstChild
        while (child != null) {
            collectCalls(child, out)
            child = child.nextSibling
        }
    }

    private fun catchNodeLeftExpr(catchNode: PsiElement): PsiElement? =
        significant(catchNode).firstOrNull { isExpressionNode(it) }

    private fun isCallPropagated(call: PsiElement): Boolean {
        var current: PsiElement? = call
        var guard = 0
        while (current != null && guard++ < 8) {
            val parent = current.parent ?: return false
            when (parent.node?.elementType) {
                T.PROPAGATE_EXPR -> return expressionChildren(parent).firstOrNull() === current
                T.PAREN_EXPR -> {
                    if (expressionChildren(parent).firstOrNull() !== current) return false
                    current = parent
                }
                else -> return false
            }
        }
        return false
    }

    private fun isTailCall(call: PsiElement, regionRoot: PsiElement, finalExpr: PsiElement?): Boolean {
        if (regionRoot === call) return true
        if (finalExpr == null) return false
        var current: PsiElement? = call
        while (current != null) {
            if (current === finalExpr) return true
            if (current === regionRoot) return false
            val parent = current.parent ?: return false
            when (parent.node?.elementType) {
                T.PROPAGATE_EXPR, T.PAREN_EXPR -> current = parent
                else -> return false
            }
        }
        return false
    }

    private fun tailExpression(regionRoot: PsiElement): PsiElement? {
        if (regionRoot.node?.elementType === T.BLOCK) {
            val items = significant(regionRoot)
            var last = items.size - 1
            while (last >= 0) {
                val t = items[last].node.elementType
                if (t === T.RBRACE || t === T.SEMICOLON) last-- else break
            }
            return if (last >= 0 && isExpressionNode(items[last])) items[last] else null
        }
        return regionRoot
    }

    private fun resultErrorTypes(type: BloodType?): List<BloodType> {
        if (type == null) return emptyList()
        return when (type) {
            is BloodType.Builtin -> if (type.name == "Result" && type.args.size >= 2) listOf(type.args[1]) else emptyList()
            is BloodType.Resolved -> {
                val decl = type.decl
                if (decl.semanticName == "Result" && type.args.size >= 2) listOf(type.args[1]) else emptyList()
            }
            else -> emptyList()
        }
    }

    // ------------------------------------------------------------------
    // Owner / callable context / constants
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
        val record = parseImpl(impl, file) ?: return null
        val ctx = BloodTypeContext(file, session.snapshot)
        val items = significant(impl)
        val env = record.typeParamNames.associateWith { BloodType.TypeParam(it) }
        return BloodTypeSyntax.parseTypeItems(
            items, record.targetStartIndex, record.targetEndIndex, ctx,
            impl.textRange.startOffset, env, null,
        )
    }

    private fun companionOwnerType(fn: BloodNamedElementImpl): BloodType? {
        val file = fn.containingFile as? BloodFile ?: return null
        val decl = BloodLookup.companionOwner(fn, file, session.snapshot)
        if (decl == null || decl.kind !in T.TYPE_LIKE_KINDS) return null
        val names = BloodTypeSyntax.typeParamNamesOf(decl.element)
        return BloodType.Resolved(decl.element, names.map { BloodType.TypeParam(it) })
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

    private fun topLevelConstType(constDecl: PsiElement): BloodType? {
        val file = constDecl.containingFile as? BloodFile ?: return null
        val owner = session.forFile(file).inference
        return owner.constants.get(constDecl) { owner.computeConstType(constDecl, file) }
    }

    private fun computeConstType(constDecl: PsiElement, file: BloodFile): BloodType? {
        val ctx = BloodTypeContext(file, session.snapshot)
        val items = significant(constDecl)
        val colon = items.indexOfFirst { it.node.elementType === T.COLON && it.firstChild == null }
        val eq = items.indexOfFirst { it.node.elementType === T.EQ && it.firstChild == null }
        if (colon >= 0) {
            val end = if (eq > colon) eq else items.size
            val type = BloodTypeSyntax.parseTypeItems(
                items, colon + 1, end, ctx, constDecl.textRange.startOffset,
                BloodTypeSyntax.typeParamsInScope(constDecl), null,
            )
            if (type != null) return type
        }
        if (eq >= 0) {
            val valueExpr = items.subList(eq + 1, items.size).firstOrNull { isExpressionNode(it) }
            if (valueExpr != null) return inferExpression(valueExpr)?.asValueType()
        }
        return null
    }

    companion object {
        private val INTEGER_SUFFIXES = listOf("u16", "u32", "u64", "i16", "i32", "i64", "u8", "i8")

        private val INDEXABLE = setOf("Vec", "buf", "Arena")

        private val EXPRESSION_NODE_TYPES: Set<IElementType> = setOf(
            T.LITERAL_EXPR, T.PATH_EXPR, T.PAREN_EXPR, T.TUPLE_EXPR, T.LIST_EXPR,
            T.COMPREHENSION_EXPR, T.UNARY_EXPR, T.BINARY_EXPR, T.ASSIGN_EXPR, T.RANGE_EXPR,
            T.IS_EXPR, T.FIELD_EXPR, T.INDEX_EXPR, T.CALL_EXPR, T.TYPE_APPLICATION_EXPR,
            T.PROPAGATE_EXPR, T.CONSTRUCT_EXPR, T.TAGGED_STRING_EXPR, T.TRY_EXPR, T.CATCH_EXPR,
            T.ASSERT_EXPR, T.FAIL_EXPR, T.RETURN_EXPR, T.BREAK_EXPR, T.CONTINUE_EXPR, T.DEFER_EXPR,
            T.ERRDEFER_EXPR, T.PROVIDE_EXPR, T.SCOPE_EXPR, T.FORK_EXPR, T.ALL_EXPR,
            T.RACE_EXPR, T.RACE_OK_EXPR, T.WITH_TIMEOUT_EXPR, T.QUOTE_EXPR, T.HOLE_EXPR,
            T.SPLICE_EXPR, T.PINNED_EXPR, T.MOVE_EXPR, T.OLD_SYNTAX_EXPR, T.ERROR_EXPR,
            T.IF_EXPR, T.WHILE_EXPR, T.FOR_EXPR, T.LOOP_EXPR, T.MATCH_EXPR, T.CLOSURE, T.BLOCK,
        )

        private val PATTERN_CONTAINERS: Set<IElementType> = setOf(
            T.MATCH_ARM, T.CATCH_ARM, T.IS_EXPR, T.LET_DECL, T.PARAM, T.FOR_EXPR, T.PATTERN,
        )
    }
}
