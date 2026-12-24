// Copyright 2026 Stanislav Yurin, AI Security Engineering LLC d/b/a Skanavi Labs
// SPDX-License-Identifier: Apache-2.0

package org.bloodlang.intellij.refactoring.extract

import com.intellij.openapi.application.ReadAction
import com.intellij.openapi.project.Project
import com.intellij.openapi.util.TextRange
import com.intellij.psi.PsiElement
import com.intellij.psi.PsiFile
import com.intellij.psi.util.PsiTreeUtil
import org.bloodlang.intellij.BloodTypes as T
import org.bloodlang.intellij.psi.BloodFile
import org.bloodlang.intellij.psi.BloodReferenceExprImpl
import org.bloodlang.intellij.refactoring.extract.BloodExpressions.Companion.children

/** Result of a headless Extract Variable invocation. */
sealed class ExtractVariableResult {
    data class Success(
        val name: String,
        val declarationText: String,
        /** Ranges in the original document whose text was replaced by [name]. */
        val replacedRanges: List<TextRange>,
        val extraOccurrencesReplaced: Int,
        val warnings: List<String>,
        /** Offset of the declared name in the edited document. */
        val nameOffset: Int,
    ) : ExtractVariableResult()

    data class Failure(val message: String) : ExtractVariableResult()
}

/**
 * Headless, test-friendly Extract Variable ("Introduce Variable") refactoring
 * for Blood.
 *
 * The selected expression is bound with `let name = expr` immediately before
 * its enclosing statement (inside the innermost enclosing `BLOCK`), and the
 * selected occurrence is replaced by `name`. The selection must be one
 * expression node in a value position, and it must run exactly once and before
 * anything else with side effects in its statement; otherwise the refactoring
 * is refused. Additional identical occurrences in the same block are replaced
 * only when the expression is side-effect free and nothing it reads changes in
 * between.
 */
class BloodExtractVariableProcessor(private val project: Project) {

    private class Plan(
        val source: String,
        val name: String,
        val declarationText: String,
        val edits: List<BloodTextEdit>,
        val replacedRanges: List<TextRange>,
        val warnings: List<String>,
        val nameOffset: Int,
    )

    fun extractVariable(
        file: PsiFile,
        selection: TextRange,
        name: String? = null,
        replaceAdditionalIdentical: Boolean = false,
    ): ExtractVariableResult {
        if (!BloodRefactorText.isBloodFile(file)) {
            return ExtractVariableResult.Failure("Extract Variable is only available for Blood files.")
        }
        BloodRefactorText.commit(file)
        val plan = try {
            ReadAction.computeBlocking<Plan, RuntimeException> { buildPlan(file, selection, name, replaceAdditionalIdentical) }
        } catch (e: BloodExtractionException) {
            return ExtractVariableResult.Failure(e.message!!)
        }
        BloodRefactorText.applyEdits(project, "Extract Variable", file, plan.source, plan.edits)?.let {
            return ExtractVariableResult.Failure(it)
        }
        return ExtractVariableResult.Success(
            name = plan.name,
            declarationText = plan.declarationText,
            replacedRanges = plan.replacedRanges,
            extraOccurrencesReplaced = plan.replacedRanges.size - 1,
            warnings = plan.warnings,
            nameOffset = plan.nameOffset,
        )
    }

    /** True when the selection is a valid expression that can be extracted. */
    fun canExtract(file: PsiFile, selection: TextRange): Boolean = suggestName(file, selection) != null

    /** Returns the name that [extractVariable] would choose for this selection, or null. */
    fun suggestName(file: PsiFile, selection: TextRange): String? {
        if (!BloodRefactorText.isBloodFile(file)) return null
        return try {
            ReadAction.computeBlocking<String, RuntimeException> { buildPlan(file, selection, null, false).name }
        } catch (_: BloodExtractionException) {
            null
        }
    }

    private class Insertion(
        val offset: Int,
        val indent: String,
        /** True when the `let` is inserted at the beginning of its own line. */
        val ownLine: Boolean,
    )

    private fun insertionPoint(text: String, block: PsiElement, statement: BlockStatement): Insertion {
        val lineStart = BloodRefactorText.lineStart(text, statement.startOffset)
        val beforeOnLine = text.substring(lineStart, statement.startOffset)
        if (beforeOnLine.isBlank()) return Insertion(lineStart, beforeOnLine, ownLine = true)
        // Inline block (`fn f() { a + b }`) or a statement after another statement on the same line.
        val lineIndent = BloodRefactorText.leadingIndentOfLine(text, block.textRange.startOffset)
        return Insertion(statement.startOffset, "$lineIndent    ", ownLine = false)
    }

    private fun buildPlan(file: PsiFile, selection: TextRange, requestedName: String?, replaceAdditional: Boolean): Plan {
        val bloodFile = file as? BloodFile ?: throw BloodExtractionException("Extract Variable is only available for Blood files.")
        val expressions = BloodExpressions(bloodFile)
        val analyzer = BloodSelectionAnalyzer(file, expressions)
        val validated = analyzer.validateExpression(selection)
        analyzer.rejectChangedEvaluation(validated)
        rejectInvisibleVariables(expressions, validated)

        val source = file.text
        val insertion = insertionPoint(source, validated.block, validated.statement)
        val name = chooseName(expressions, validated, insertion, requestedName)
        val annotation = requiredAnnotation(expressions, validated)?.let { ": $it" } ?: ""
        val declaration = "let $name$annotation = ${validated.text}"
        val insertedText = if (insertion.ownLine) "${insertion.indent}$declaration\n" else "$declaration\n${insertion.indent}"

        val edits = ArrayList<BloodTextEdit>()
        val replaced = arrayListOf(TextRange(validated.startOffset, validated.endOffset))
        edits.add(BloodTextEdit(TextRange.from(insertion.offset, 0), insertedText))
        edits.add(BloodExpressions.replacement(validated.node, name))
        val warnings = ArrayList<String>()
        if (replaceAdditional) {
            for (occurrence in additionalOccurrences(file, expressions, analyzer, validated, name, warnings)) {
                edits.add(BloodExpressions.replacement(occurrence, name))
                replaced.add(occurrence.textRange)
            }
        }
        val nameOffset = insertion.offset + (if (insertion.ownLine) insertion.indent.length else 0) + "let ".length
        return Plan(source, name, declaration, edits, replaced, warnings, nameOffset)
    }

    /** Every local the expression reads must be the same binding where the `let` is inserted. */
    private fun rejectInvisibleVariables(expressions: BloodExpressions, validated: ValidatedExpression) {
        for (free in validated.freeVariables) {
            if (expressions.model.resolveLocal(free.semanticName, validated.statement.startOffset)?.element !== free.bindingElement) {
                throw BloodExtractionException(
                    "The expression uses `${free.semanticName}`, which is not visible where the `let` would be inserted. " +
                        "Extract it inside the scope that binds `${free.semanticName}` instead.",
                )
            }
        }
    }

    /**
     * A type for expressions that take theirs from the place they are written
     * in (`[1, 2]`, `.None`, a slice bound to a `view`) and would mean something
     * else, or nothing, in an unannotated `let`.
     */
    private fun requiredAnnotation(expressions: BloodExpressions, validated: ValidatedExpression): String? {
        val node = validated.node
        val leadingDot = generateSequence(node) { it.firstChild }.last().node.elementType === T.DOT
        val byteString = node.node.elementType === T.LITERAL_EXPR && node.firstChild.node.elementType === T.BYTE_STRING
        val list = node.node.elementType === T.LIST_EXPR
        val slice = node.node.elementType === T.INDEX_EXPR && children(node).any { it.node.elementType === T.RANGE_EXPR }
        val parent = node.parent
        // `0` in `0..v.len()` gets its type from the other end only while it is written there.
        val rangeEnd = parent.node.elementType === T.RANGE_EXPR && expressions.isUntypedLiteral(node)
        if (!leadingDot && !byteString && !list && !slice && !rangeEnd) return null
        if (parent.node.elementType === T.LET_DECL) {
            // The binding that holds the value today says exactly what it is.
            children(parent).getOrNull(1)?.let { BloodSignatures.declaredType(it) }?.let { return it }
        }
        val expected = expressions.expectedType(node)?.let { expressions.render(it, node.textRange.startOffset) }
        if (slice) return null
        if (expected != null) return expected
        val typedList = list && children(node).filter { BloodExpressions.isExpression(it) }.let { items ->
            items.isNotEmpty() && !expressions.isUntypedLiteral(items.first())
        }
        if (byteString || typedList) return null
        throw BloodExtractionException(
            "The type of `${BloodRefactorText.snippet(validated.text, 0, validated.text.length)}` comes from where it is written, " +
                "and it could not be determined; bind it with an annotated `let` first.",
        )
    }

    // ------------------------------------------------------------------
    // Naming
    // ------------------------------------------------------------------

    private fun chooseName(
        expressions: BloodExpressions,
        validated: ValidatedExpression,
        insertion: Insertion,
        requestedName: String?,
    ): String {
        val model = expressions.model
        // A new binding is visible in the rest of the block, so it must not take over any name used there.
        val usedInBlock = BloodRefactorText.tokensIn(validated.block, insertion.offset, validated.block.textRange.endOffset)
            .filter { it.type === T.IDENTIFIER && BloodRefactorText.prevSignificantLeaf(it.leaf)?.node?.elementType !== T.DOT }
            .filter { it.leaf.parent is BloodReferenceExprImpl || BloodRefactorText.nextSignificantLeaf(it.leaf)?.node?.elementType !== T.COLON }
            .mapTo(HashSet()) { it.semanticText }
        val topLevelNames = model.topLevel.mapTo(HashSet()) { it.name }
        fun isUsed(candidate: String): Boolean {
            val semantic = T.semanticName(candidate)
            return semantic in topLevelNames || semantic in usedInBlock ||
                listOf(insertion.offset, validated.startOffset, validated.statement.terminatedEndOffset)
                    .any { model.resolveLocal(semantic, it) != null }
        }
        if (requestedName != null) {
            if (!BloodRefactorText.isValidIdentifier(requestedName)) {
                throw BloodExtractionException(
                    "`$requestedName` is not a valid Blood identifier. Use a letter or `_` followed by letters, digits or `_`, or a raw identifier such as `r#type`.",
                )
            }
            if (isUsed(requestedName)) {
                throw BloodExtractionException("A declaration named `$requestedName` is already visible here; choose another name.")
            }
            return requestedName
        }
        val base = suggestBaseName(expressions, validated)
        return generateSequence(0) { it + 1 }.map { if (it == 0) base else "${base}_$it" }.first { !isUsed(it) }
    }

    /** `l.qty` suggests `qty`, `compute(a)` suggests `compute_result`. */
    private fun suggestBaseName(expressions: BloodExpressions, validated: ValidatedExpression): String {
        val node = validated.node
        val name = when (node.node.elementType) {
            T.PATH_EXPR, T.FIELD_EXPR -> (children(node).last() as? BloodReferenceExprImpl)?.identifierText
            T.CALL_EXPR -> expressions.calleeReference(node)?.let { "${it.identifierText}_result" }
            else -> null
        }
        return name?.takeIf {
            BloodRefactorText.isValidIdentifier(it) && validated.freeVariables.none { free -> free.semanticName == it }
        } ?: "value"
    }

    // ------------------------------------------------------------------
    // Additional occurrences
    // ------------------------------------------------------------------

    private fun additionalOccurrences(
        file: PsiFile,
        expressions: BloodExpressions,
        analyzer: BloodSelectionAnalyzer,
        validated: ValidatedExpression,
        chosenName: String,
        warnings: MutableList<String>,
    ): List<PsiElement> {
        if (expressions.mayHaveSideEffects(validated.node)) {
            warnings.add(
                "Additional identical occurrences were not replaced because " +
                    "`${BloodRefactorText.snippet(validated.text, 0, validated.text.length)}` may have side effects.",
            )
            return emptyList()
        }
        val block = validated.block
        val changedAt = firstChangeOf(expressions, validated)
        return PsiTreeUtil.collectElements(block) {
            it.node.elementType === validated.node.node.elementType && it.textRange.startOffset >= validated.statement.startOffset &&
                it !== validated.node && it.textMatches(validated.text) && it.textRange.endOffset <= changedAt
        }.filter { candidate ->
            // Only values in this block itself: nested scopes may rebind names or run repeatedly.
            val range = candidate.textRange
            if (analyzer.enclosingBlock(range) !== block || expressions.model.resolveLocal(T.semanticName(chosenName), range.startOffset) != null) {
                return@filter false
            }
            try {
                val occurrence = analyzer.validateExpression(range)
                occurrence.freeVariables.all { free ->
                    validated.freeVariables.any { it.semanticName == free.semanticName && it.bindingElement === free.bindingElement }
                } && occurrence.node.textRange == range && !isConditional(candidate, block)
            } catch (_: BloodExtractionException) {
                false
            }
        }
    }

    private fun isConditional(candidate: PsiElement, block: PsiElement): Boolean =
        generateSequence(candidate.parent) { it.parent }.takeWhile { it !== block }
            .any { it.node.elementType in setOf(T.CLOSURE, T.MATCH_ARM, T.CATCH_ARM, T.WHILE_EXPR, T.COMPREHENSION_EXPR) }

    /** Offset from which a local that the expression reads may hold another value. */
    private fun firstChangeOf(expressions: BloodExpressions, validated: ValidatedExpression): Int {
        val bindings = validated.freeVariables.mapTo(HashSet()) { it.bindingElement }
        return BloodExpressions.references(validated.block)
            .filter { it.textRange.startOffset >= validated.statement.startOffset && it.reference.resolve() in bindings }
            .filter { reference ->
                val use = expressions.placeUse(reference)
                use.mode === BloodAccessMode.MUT ||
                    use.isReceiver && use.mode === BloodAccessMode.UNKNOWN && !expressions.isCopy(use.receiverType)
            }
            .minOfOrNull { it.textRange.startOffset } ?: Int.MAX_VALUE
    }
}
