// Copyright 2026 Stanislav Yurin, AI Security Engineering LLC d/b/a Skanavi Labs
// SPDX-License-Identifier: Apache-2.0

package org.bloodlang.intellij.refactoring.extract

import com.intellij.openapi.util.TextRange
import com.intellij.psi.PsiElement
import com.intellij.psi.PsiErrorElement
import com.intellij.psi.PsiFile
import com.intellij.psi.PsiNameIdentifierOwner
import com.intellij.psi.util.PsiTreeUtil
import org.bloodlang.intellij.BloodTypes as T
import org.bloodlang.intellij.psi.BloodFile
import org.bloodlang.intellij.psi.BloodNamedElementImpl
import org.bloodlang.intellij.psi.BloodReferenceExprImpl
import org.bloodlang.intellij.refactoring.extract.BloodExpressions.Companion.children
import org.bloodlang.intellij.refactoring.extract.BloodExpressions.Companion.isExpression
import org.bloodlang.intellij.refactoring.extract.BloodExpressions.Companion.nextSignificant
import org.bloodlang.intellij.resolve.BloodLocalBinding
import org.bloodlang.intellij.semantics.BloodReceiver

/** Thrown internally when a selection cannot be refactored safely; the message is shown to the user. */
internal class BloodExtractionException(message: String) : RuntimeException(message)

/** One statement of a `BLOCK`: its node with any leading attributes, without a trailing `;`. */
internal class BlockStatement(
    val node: PsiElement,
    val startOffset: Int,
    val endOffset: Int,
    /** End including the `;` that terminates the statement, or [endOffset]. */
    val terminatedEndOffset: Int,
) {
    val hasSemicolon: Boolean get() = terminatedEndOffset > endOffset
}

internal object BloodBlockStatements {

    fun statements(block: PsiElement): List<BlockStatement> {
        val result = ArrayList<BlockStatement>()
        var start: PsiElement? = null
        for (child in children(block)) {
            when (child.node.elementType) {
                T.LBRACE, T.RBRACE, T.SEMICOLON -> continue
                T.ATTRIBUTE -> {
                    if (start == null) start = child
                    continue
                }
            }
            val end = child.textRange.endOffset
            val semicolon = nextSignificant(child)?.takeIf { it.node.elementType === T.SEMICOLON }
            result.add(
                BlockStatement(
                    child,
                    (start ?: child).textRange.startOffset,
                    end,
                    semicolon?.textRange?.endOffset ?: end,
                ),
            )
            start = null
        }
        return result
    }
}

internal class FreeVariable(
    /** Source spelling of the declaration (keeps `r#` for raw identifiers). */
    val sourceName: String,
    val semanticName: String,
    val binding: BloodLocalBinding,
    val references: List<PsiElement>,
) {
    val bindingElement: PsiElement get() = binding.element
}

internal class ValidatedExpression(
    val startOffset: Int,
    val endOffset: Int,
    val text: String,
    /** The selected expression node; a `REFERENCE_EXPR` for a name inside a path, shorthand field or `$name` hole. */
    val node: PsiElement,
    val block: PsiElement,
    val statement: BlockStatement,
    val freeVariables: List<FreeVariable>,
)

internal class ValidatedStatementSelection(
    val startOffset: Int,
    val endOffset: Int,
    val block: PsiElement,
    val statements: List<BlockStatement>,
)

internal class BloodSelectionAnalyzer(private val file: PsiFile, private val expressions: BloodExpressions) {

    private val source: String = file.text

    // ------------------------------------------------------------------
    // Selection boundaries
    // ------------------------------------------------------------------

    /** Trims whitespace and a trailing comment, and expands a caret to the name or literal under it. */
    fun normalizeSelection(rawSelection: TextRange): TextRange {
        if (rawSelection.isEmpty) {
            return BloodRefactorText.selectionForCaret(file, rawSelection.startOffset)
                ?: throw BloodExtractionException("Place the caret on an expression or select one to extract.")
        }
        val trimmed = BloodRefactorText.trimSelection(source, rawSelection.startOffset, rawSelection.endOffset)
            ?: throw BloodExtractionException("The selection is empty.")
        val tokens = BloodRefactorText.tokensIn(file, trimmed.startOffset, trimmed.endOffset)
        val lastCode = tokens.lastOrNull { !it.isComment } ?: throw BloodExtractionException("The selection contains only a comment.")
        if (tokens.first().isComment) {
            throw BloodExtractionException("The selection starts with a comment; select only code.")
        }
        return TextRange(trimmed.startOffset, minOf(trimmed.endOffset, lastCode.endOffset))
    }

    private fun tokensOf(selection: TextRange): List<BloodToken> {
        val tokens = BloodRefactorText.tokensIn(file, selection.startOffset, selection.endOffset)
        if (tokens.first().startOffset != selection.startOffset) {
            throw BloodExtractionException("The selection starts in the middle of a token (`${tokens.first().text}`); select complete code.")
        }
        if (tokens.last().endOffset != selection.endOffset) {
            throw BloodExtractionException("The selection ends in the middle of a token (`${tokens.last().text}`); select complete code.")
        }
        return tokens
    }

    fun enclosingBlock(range: TextRange): PsiElement? =
        generateSequence(file.findElementAt(range.startOffset)) { it.parent }
            .takeWhile { it !is PsiFile }
            .firstOrNull { it.node.elementType === T.BLOCK && it.textRange.contains(range) && it.textRange != range }

    private fun rejectBrokenCode(element: PsiElement) {
        val declaration = generateSequence(element) { it.parent }.takeWhile { it !is PsiFile }.last()
        if (PsiTreeUtil.findChildOfType(declaration, PsiErrorElement::class.java) != null) {
            throw BloodExtractionException("The enclosing declaration has a syntax error; fix it first.")
        }
    }

    // ------------------------------------------------------------------
    // Expression selection
    // ------------------------------------------------------------------

    fun validateExpression(rawSelection: TextRange): ValidatedExpression {
        val selection = normalizeSelection(rawSelection)
        val tokens = tokensOf(selection)
        BloodTokenRules.invalidStartReason(tokens.first())?.let {
            throw BloodExtractionException("The selection is not a complete expression: $it.")
        }
        BloodTokenRules.invalidEndReason(tokens.last())?.let {
            throw BloodExtractionException("The selection is not a complete expression: $it.")
        }
        if (tokens.any { it.isComment }) {
            throw BloodExtractionException("The selection includes a comment; select only the expression so the comment is preserved.")
        }
        val block = enclosingBlock(selection)
            ?: throw BloodExtractionException("The selection is not inside a function or block body.")
        rejectBrokenCode(block)
        rejectNamesPatternsAndTypes(tokens)
        val node = expressionAt(selection)
        rejectNonValuePosition(node)
        val statement = BloodBlockStatements.statements(block)
            .firstOrNull { selection.startOffset >= it.startOffset && selection.endOffset <= it.endOffset }
            ?: throw BloodExtractionException("The selection spans multiple statements; select an expression within one statement.")
        return ValidatedExpression(
            startOffset = selection.startOffset,
            endOffset = selection.endOffset,
            text = selection.substring(source),
            node = node,
            block = block,
            statement = statement,
            freeVariables = freeVariables(selection),
        )
    }

    /** The expression node that covers exactly [selection]. */
    private fun expressionAt(selection: TextRange): PsiElement {
        val leaf = file.findElementAt(selection.startOffset)!!
        val covering = generateSequence(leaf) { it.parent }.takeWhile { it !is PsiFile && it.textRange.startOffset == selection.startOffset }
        val exact = covering.filter { it.textRange == selection }.toList()
        exact.lastOrNull { isExpression(it) }?.let { found ->
            if (found.node.elementType !in BloodExpressions.VALUE_TYPES) {
                throw BloodExtractionException(
                    if (found.node.elementType === T.CLOSURE) {
                        "A closure literal can only be written as a call argument; it cannot be extracted."
                    } else {
                        "The selection is a statement, not a value; select an expression or complete statements."
                    },
                )
            }
            return found
        }
        val name = exact.firstOrNull { it is BloodReferenceExprImpl }
        val path = name?.parent?.takeIf { it.node.elementType === T.PATH_EXPR }
        if (name != null) {
            if (BloodExpressions.prevSignificant(name)?.node?.elementType === T.DOT) {
                throw BloodExtractionException("The selection is the member part of a member access; select the whole expression (for example `value.member`).")
            }
            if (path != null || isStandaloneName(name)) return name
        }
        throw BloodExtractionException(
            "The selection is not one complete expression. Operators group by precedence (in `a * b + c`, `b + c` is not an " +
                "operand); select a whole expression, or complete statements for Extract Function.",
        )
    }

    /** A shorthand struct-literal field or a `$name` hole: a value written as a bare name. */
    private fun isStandaloneName(name: PsiElement): Boolean {
        val container = name.parent.node.elementType
        if (container === T.STRING_HOLE) return true
        return container === T.STRUCT_LITERAL && nextSignificant(name)?.node?.elementType in setOf(T.COMMA, T.RBRACE) &&
            BloodExpressions.prevSignificant(name)?.node?.elementType in setOf(T.COMMA, T.LBRACE)
    }

    private fun rejectNamesPatternsAndTypes(tokens: List<BloodToken>) {
        val covered = TextRange(tokens.first().startOffset, tokens.last().endOffset)
        if (tokens.any { isDeclaredNameOfOuterBinding(it.leaf, covered) }) {
            throw BloodExtractionException("The selection includes a declaration or binding name; select an expression or complete statements instead.")
        }
        for (token in tokens) {
            val outerLet = generateSequence(token.leaf) { it.parent }.takeWhile { it !is PsiFile }
                .firstOrNull { it.node.elementType === T.LET_DECL && !covered.contains(it.textRange) } ?: continue
            val assign = outerLet.node.findChildByType(T.EQ)
            if (assign == null || token.startOffset < assign.startOffset) {
                throw BloodExtractionException("The selection is inside a `let` binding pattern or type annotation; select the initializer expression instead.")
            }
        }
    }

    /** True for a declared name whose binding construct reaches beyond the selection. */
    private fun isDeclaredNameOfOuterBinding(leaf: PsiElement, covered: TextRange): Boolean {
        val named = generateSequence(leaf.parent) { it.parent }.firstOrNull { it is BloodNamedElementImpl || it is PsiFile }
        if (named !is BloodNamedElementImpl || named.nameIdentifier !== leaf) return false
        return named.kind !== T.BINDER || !covered.contains(named.parent.textRange)
    }

    /** Literals and ranges are also patterns: `match n { 0..9 => .. }`, `x is 1`. */
    private fun rejectPattern(node: PsiElement) {
        var child = node
        while (child.parent !is PsiFile && child.node.elementType !== T.BLOCK) {
            val parent = child.parent
            val inPattern = when (parent.node.elementType) {
                T.MATCH_ARM, T.CATCH_ARM -> children(parent).takeWhile { it !== child }
                    .none { it.node.elementType === T.FAT_ARROW || BloodExpressions.isKeyword(it, "if") }
                T.IS_EXPR -> children(parent).first() !== child
                else -> false
            }
            if (inPattern) throw BloodExtractionException("The selection is inside a pattern; select an expression instead.")
            child = parent
        }
    }

    private fun rejectNonValuePosition(node: PsiElement) {
        val parent = node.parent
        val parentType = parent.node.elementType
        if ((parentType === T.CALL_EXPR || parentType === T.TYPE_APPLICATION_EXPR || parentType === T.TAGGED_STRING_EXPR) &&
            children(parent).first() === node
        ) {
            throw BloodExtractionException("The selection is only the callee of a call; select the whole call expression.")
        }
        if (BloodExpressions.prevSignificant(node)?.let { BloodExpressions.isKeyword(it, "else") } == true) {
            throw BloodExtractionException("The selection is an `else` branch; select the code inside its braces.")
        }
        val provided = if (parentType === T.ASSIGN_EXPR) parent.parent.node.elementType else parentType
        if (provided === T.PROVIDE_EXPR && node.node.elementType !== T.BLOCK) {
            throw BloodExtractionException("The selection names a layer in `provide`, not a value.")
        }
        if (node.node.elementType === T.RANGE_EXPR && parentType === T.INDEX_EXPR) {
            throw BloodExtractionException("A slice range can only be written inside the brackets; select the whole slice or one end of the range.")
        }
        if (node.node.elementType === T.BLOCK && parentType !in BLOCK_VALUE_PARENTS &&
            !(parentType === T.LET_DECL && BloodExpressions.prevSignificant(node)?.node?.elementType === T.EQ)
        ) {
            throw BloodExtractionException("The selection is the body of the surrounding construct; select the code inside the braces.")
        }
        rejectPattern(node)
        if (expressions.isPlace(node)) {
            val use = expressions.placeUse(node)
            if (use.mode === BloodAccessMode.MUT) {
                throw BloodExtractionException(
                    "`${snippet(node)}` is assigned to or modified here; a copy would be changed instead of the original.",
                )
            }
            if (use.isMarkedMove) {
                throw BloodExtractionException("`${snippet(node)}` is moved here; select the whole call instead.")
            }
            if (use.isReceiver && use.mode === BloodAccessMode.UNKNOWN && !expressions.isCopy(use.receiverType)) {
                throw BloodExtractionException(
                    "The method called on `${snippet(node)}` may modify it, and its declaration was not found; select the whole call instead.",
                )
            }
        }
        val name = (node as? BloodReferenceExprImpl) ?: children(node).lastOrNull() as? BloodReferenceExprImpl
        if (name != null && (node === name || node.node.elementType === T.PATH_EXPR)) {
            val receiver = expressions.session.inference.inferReferenceReceiver(name)
            if (receiver is BloodReceiver.TypeQualifier) {
                throw BloodExtractionException("`${node.text}` names a type or service, not a value.")
            }
            if (receiver is BloodReceiver.FunctionValue || receiver is BloodReceiver.BuiltinFunction) {
                throw BloodExtractionException("`${node.text}` names a function; Blood cannot store it in a variable or return it.")
            }
            // Only the leading names of a longer path (`p` in `p.x`) can be something else, such as a namespace.
            if (node === name && parentType === T.PATH_EXPR && receiver == null) {
                throw BloodExtractionException("`${node.text}` is part of a path and does not resolve to a value; select the whole path.")
            }
        }
        rejectUnhandledFailure(node)
        val quote = generateSequence(node) { it.parent }.takeWhile { it !is PsiFile }.any { it.node.elementType === T.QUOTE_EXPR }
        if (quote) throw BloodExtractionException("The selection is inside a `quote`; it is code for later, not a value.")
        for (binder in PsiTreeUtil.collectElements(node) { it.node.elementType === T.BINDER }) {
            val used = BloodExpressions.references(BloodExpressions.enclosingCallable(node) ?: file).any {
                !node.textRange.contains(it.textRange) && it.reference.resolve() === binder
            }
            if (used) throw BloodExtractionException("The selection binds `${binder.text}`, which is used outside it.")
        }
    }

    /** A call that can fail must keep the `?`, `try` or `??` that handles the failure. */
    private fun rejectUnhandledFailure(node: PsiElement) {
        val parent = node.parent
        val handled = when (parent.node.elementType) {
            T.PROPAGATE_EXPR, T.TRY_EXPR, T.CATCH_EXPR -> true
            T.BINARY_EXPR -> BloodExpressions.operator(parent) === T.QQ && children(parent).first() === node
            else -> false
        }
        if (!handled) return
        val type = expressions.typeOf(node)
        val fails = node.node.elementType === T.CALL_EXPR &&
            expressions.calleeDeclaration(node)?.let { BloodSignatures.clause(it, "fails") } != null
        if (type == null || !expressions.isOptionOrResult(type) || fails) {
            throw BloodExtractionException(
                "The selection can fail and the failure is handled right after it; include the `?`, `??` or `try` in the selection.",
            )
        }
    }

    private fun snippet(element: PsiElement): String =
        BloodRefactorText.snippet(source, element.textRange.startOffset, element.textRange.endOffset)

    // ------------------------------------------------------------------
    // Evaluation order
    // ------------------------------------------------------------------

    /**
     * Refuses expressions that a `let` before the statement would evaluate in
     * other circumstances or in another order than the original code does.
     */
    fun rejectChangedEvaluation(expression: ValidatedExpression) {
        val constant = expressions.isConstant(expression.node)
        val statement = expression.statement.node
        var child = expression.node
        while (child !== statement) {
            val parent = child.parent
            conditionalReason(child, parent)?.let { throw BloodExtractionException(it) }
            for (earlier in children(parent).takeWhile { it !== child }) {
                if (!constant && expressions.mayHaveSideEffects(earlier)) {
                    throw BloodExtractionException(
                        "`${snippet(earlier)}` runs before the selection and may have side effects; extracting the selection would run it first.",
                    )
                }
            }
            child = parent
        }
        rejectReadsOfLaterChange(expression)
    }

    private fun conditionalReason(child: PsiElement, parent: PsiElement): String? {
        val before = generateSequence(BloodExpressions.prevSignificant(child)) { BloodExpressions.prevSignificant(it) }
        return when (parent.node.elementType) {
            T.CLOSURE -> "Cannot extract from inside a closure body: the value would be evaluated once instead of on every call of the closure."
            T.MATCH_ARM, T.CATCH_ARM -> "Cannot extract from inside a match/catch arm: the expression is evaluated only when the arm is tried."
            T.WHILE_EXPR -> if (child.node.elementType === T.BLOCK) null else "Cannot extract from a while condition: it is evaluated on every iteration."
            T.IF_EXPR ->
                if (BloodExpressions.prevSignificant(parent)?.let { BloodExpressions.isKeyword(it, "else") } == true) {
                    "Cannot extract from an `else if` condition: it is evaluated only when the earlier conditions are false."
                } else {
                    null
                }
            T.BINARY_EXPR -> {
                val operator = children(parent).firstOrNull { !isExpression(it) }
                if (operator?.node?.elementType in setOf(T.AMPAMP, T.PIPE_PIPE, T.QQ) && children(parent).first() !== child) {
                    "Cannot extract from the right side of `${operator?.text}`: it is evaluated only when the left side requires it."
                } else {
                    null
                }
            }
            T.COMPREHENSION_EXPR ->
                if (child.node.elementType === T.FOR_EXPR && children(parent).first { it.node.elementType === T.FOR_EXPR } === child) null
                else COMPREHENSION
            T.FOR_EXPR ->
                if (parent.parent.node.elementType === T.COMPREHENSION_EXPR && before.any { BloodExpressions.isKeyword(it, "if") }) COMPREHENSION else null
            T.DEFER_EXPR, T.ERRDEFER_EXPR -> "Cannot extract from a deferred call: it is evaluated when the block exits."
            T.ALL_EXPR, T.RACE_EXPR, T.RACE_OK_EXPR, T.FORK_EXPR -> "Cannot extract from a concurrent branch: it would no longer run in its own task."
            T.TRY_EXPR, T.CATCH_EXPR -> "Cannot extract from the operand of `try`: a failure of the extracted value would no longer be handled there."
            else -> null
        }
    }

    /** `x + bump(mut x)`: moving the call first would change what the earlier operand reads. */
    private fun rejectReadsOfLaterChange(expression: ValidatedExpression) {
        for (free in expression.freeVariables) {
            if (free.references.none { expressions.placeUse(it).mode === BloodAccessMode.MUT }) continue
            val readBefore = BloodExpressions.references(expression.statement.node).any {
                it.textRange.endOffset <= expression.startOffset && it.reference.resolve() === free.bindingElement
            }
            if (readBefore) {
                throw BloodExtractionException("The selection modifies `${free.semanticName}`, which is read earlier in the same statement.")
            }
        }
    }

    // ------------------------------------------------------------------
    // Statement selection
    // ------------------------------------------------------------------

    /** Statements that [selection] covers completely, or null when its edges are inside a statement. */
    fun statementsCovering(selection: TextRange): ValidatedStatementSelection? {
        val block = enclosingBlock(selection) ?: return null
        val covered = BloodBlockStatements.statements(block)
            .filter { it.endOffset > selection.startOffset && it.startOffset < selection.endOffset }
        val first = covered.firstOrNull() ?: return null
        val last = covered.last()
        if (selection.startOffset != first.startOffset) return null
        if (selection.endOffset != last.endOffset && selection.endOffset != last.terminatedEndOffset) return null
        rejectBrokenCode(block)
        return ValidatedStatementSelection(selection.startOffset, selection.endOffset, block, covered)
    }

    // ------------------------------------------------------------------
    // Free variables
    // ------------------------------------------------------------------

    /** Locals declared outside [range] that the code in it uses, in order of first use. */
    fun freeVariables(range: TextRange): List<FreeVariable> {
        if (file !is BloodFile) return emptyList()
        class Use(val binding: BloodLocalBinding, val references: MutableList<PsiElement> = ArrayList())
        val uses = LinkedHashMap<String, Use>()
        for (token in BloodRefactorText.tokensIn(file, range.startOffset, range.endOffset)) {
            val leaf = token.leaf
            if (token.type !== T.IDENTIFIER || !isFreeNamePosition(leaf)) continue
            val name = token.semanticText
            val binding = expressions.model.resolveLocal(name, token.startOffset) ?: continue
            if (range.contains(binding.element.textRange)) continue
            val use = uses.getOrPut(name) { Use(binding) }
            if (use.binding.element !== binding.element) {
                throw BloodExtractionException(
                    "The selection references two different bindings named `$name`; split the extraction or rename one binding first.",
                )
            }
            use.references.add(leaf.parent as? BloodReferenceExprImpl ?: leaf)
        }
        return uses.map { (name, use) ->
            val declared = (use.binding.element as PsiNameIdentifierOwner).nameIdentifier?.text ?: name
            FreeVariable(declared, name, use.binding, use.references)
        }
    }

    /** False for declared names, contextual keywords, members (`value.field`) and labels (`field: value`). */
    private fun isFreeNamePosition(leaf: PsiElement): Boolean {
        if (BloodRefactorText.isInsideDeclarationName(leaf, file) || BloodRefactorText.isInsideContextualKeyword(leaf)) return false
        if (BloodRefactorText.prevSignificantLeaf(leaf)?.node?.elementType === T.DOT) return false
        return leaf.parent is BloodReferenceExprImpl || BloodRefactorText.nextSignificantLeaf(leaf)?.node?.elementType !== T.COLON
    }

    private companion object {
        /** Constructs in which a block is a value and not a body. */
        val BLOCK_VALUE_PARENTS = setOf(T.BLOCK, T.PAREN_EXPR, T.ARGUMENT, T.BINARY_EXPR, T.MATCH_ARM, T.CATCH_ARM, T.ASSIGN_EXPR)

        const val COMPREHENSION = "Cannot extract from the element or filter of a comprehension: it is evaluated for every element."
    }
}

/** Reads the clauses of a function, operation or layer header. */
internal object BloodSignatures {

    private val CLAUSE_WORDS = setOf("needs", "fails", "from", "where")

    /** Source text of the [word] clause (`fails { A, B }`), or null when the header has none. */
    fun clause(declaration: PsiElement, word: String): String? {
        val header = children(declaration)
        val start = header.indexOfFirst { it.node.elementType === T.CONTEXTUAL_KEYWORD && it.text == word }
        if (start < 0) return null
        var end = start + 1
        if (header.getOrNull(end)?.node?.elementType === T.LBRACE) {
            while (end < header.size && header[end].node.elementType !== T.RBRACE) end++
        } else {
            while (end + 1 < header.size && !endsClause(header[end + 1])) end++
        }
        val last = header.getOrNull(end) ?: return null
        return declaration.containingFile.text.substring(header[start].textRange.startOffset, last.textRange.endOffset)
    }

    private fun endsClause(element: PsiElement): Boolean = when (element.node.elementType) {
        T.BLOCK, T.LBRACE, T.SEMICOLON, T.ATTRIBUTE -> true
        T.CONTEXTUAL_KEYWORD -> element.text in CLAUSE_WORDS
        T.KEYWORD -> element.text == "requires" || element.text == "ensures"
        else -> false
    }

    /** Declared type text of a parameter or annotated `let` binder. */
    fun declaredType(binding: PsiElement): String? {
        if (binding is BloodNamedElementImpl && binding.kind === T.PARAM) return binding.typeText
        val let = binding.parent?.takeIf { it.node.elementType === T.LET_DECL } ?: return null
        val parts = children(let)
        if (parts.getOrNull(1) !== binding || parts.getOrNull(2)?.node?.elementType !== T.COLON) return null
        val end = parts.firstOrNull { it.node.elementType === T.EQ }?.textRange?.startOffset ?: let.textRange.endOffset
        return let.containingFile.text.substring(parts[2].textRange.endOffset, end).trim().takeIf { it.isNotEmpty() }
    }
}
