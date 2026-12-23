package org.bloodlang.intellij.refactoring.extract

import com.intellij.openapi.application.ReadAction
import com.intellij.openapi.project.Project
import com.intellij.openapi.util.TextRange
import com.intellij.psi.PsiElement
import com.intellij.psi.PsiFile
import org.bloodlang.intellij.BloodTypes as T
import org.bloodlang.intellij.psi.BloodFile
import org.bloodlang.intellij.resolve.BloodFileModel

/** Result of a headless Extract Variable invocation. */
sealed class ExtractVariableResult {
    data class Success(
        val name: String,
        val declarationText: String,
        /** Ranges in the original document whose text was replaced by [name]. */
        val replacedRanges: List<TextRange>,
        val extraOccurrencesReplaced: Int,
        val warnings: List<String>,
    ) : ExtractVariableResult()

    data class Failure(val message: String) : ExtractVariableResult()
}

/**
 * Headless, test-friendly Extract Variable ("Introduce Variable") refactoring
 * for Blood.
 *
 * The selected expression is bound with `let name = expr` immediately before
 * its enclosing statement (inside the innermost enclosing `BLOCK`), and the
 * selected occurrence is replaced by `name`. Additional identical occurrences
 * inside the same block are replaced only when the expression is side-effect
 * free, no local it reads is shadowed there, and the replacement is scope-safe.
 *
 * The processor never opens a dialog and performs at most one write command,
 * so it can be called from tests and from an editor action handler alike.
 */
class BloodExtractVariableProcessor(private val project: Project) {

    private sealed class PlanOutcome {
        data class Failure(val message: String) : PlanOutcome()
        class Planned(
            val name: String,
            val declarationText: String,
            val edits: List<BloodTextEdit>,
            val replacedRanges: List<TextRange>,
            val extraCount: Int,
            val warnings: List<String>,
        ) : PlanOutcome()
    }

    fun extractVariable(
        file: PsiFile,
        selection: TextRange,
        name: String? = null,
        replaceAdditionalIdentical: Boolean = false,
    ): ExtractVariableResult {
        if (!BloodRefactorText.isBloodFile(file)) {
            return ExtractVariableResult.Failure("Extract Variable is only available for Blood files.")
        }
        val outcome = ReadAction.compute<PlanOutcome, RuntimeException> {
            planOutcome(file, selection, name, replaceAdditionalIdentical)
        }
        return when (outcome) {
            is PlanOutcome.Failure -> ExtractVariableResult.Failure(outcome.message)
            is PlanOutcome.Planned -> {
                val applied = BloodRefactorText.applyEdits(project, "Extract Variable", file, outcome.edits)
                if (!applied) {
                    ExtractVariableResult.Failure("Could not edit ${file.name}: the document is not editable.")
                } else {
                    ExtractVariableResult.Success(
                        name = outcome.name,
                        declarationText = outcome.declarationText,
                        replacedRanges = outcome.replacedRanges,
                        extraOccurrencesReplaced = outcome.extraCount,
                        warnings = outcome.warnings,
                    )
                }
            }
        }
    }

    /** True when the selection is a valid expression that can be extracted. */
    fun canExtract(file: PsiFile, selection: TextRange): Boolean {
        if (!BloodRefactorText.isBloodFile(file)) return false
        return ReadAction.compute<Boolean, RuntimeException> {
            try {
                val validated = BloodSelectionAnalyzer.validateExpression(file, selection)
                // Run the full plan (without editing) so scope/collision errors disable the action too.
                buildPlan(file, validated, null, false)
                true
            } catch (e: BloodExtractionException) {
                false
            }
        }
    }

    /** Returns the name that [extractVariable] would choose for this selection, or null. */
    fun suggestName(file: PsiFile, selection: TextRange): String? {
        if (!BloodRefactorText.isBloodFile(file)) return null
        return ReadAction.compute<String?, RuntimeException> {
            try {
                val validated = BloodSelectionAnalyzer.validateExpression(file, selection)
                val insertion = insertionPoint(file, validated.block, validated.statement)
                val candidate = chooseName(file, validated, insertion, null)
                candidate
            } catch (e: BloodExtractionException) {
                null
            }
        }
    }

    private fun planOutcome(
        file: PsiFile,
        selection: TextRange,
        name: String?,
        replaceAdditional: Boolean,
    ): PlanOutcome {
        return try {
            val validated = BloodSelectionAnalyzer.validateExpression(file, selection)
            val plan = buildPlan(file, validated, name, replaceAdditional)
            PlanOutcome.Planned(
                name = plan.name,
                declarationText = plan.declarationText,
                edits = plan.edits,
                replacedRanges = plan.replacedRanges,
                extraCount = plan.extraCount,
                warnings = plan.warnings,
            )
        } catch (e: BloodExtractionException) {
            PlanOutcome.Failure(e.message ?: "Cannot extract this selection.")
        }
    }

    private class BuiltPlan(
        val name: String,
        val declarationText: String,
        val edits: List<BloodTextEdit>,
        val replacedRanges: List<TextRange>,
        val extraCount: Int,
        val warnings: List<String>,
    )

    private data class Insertion(
        val offset: Int,
        val indent: String,
        /** True when the `let` is inserted at the beginning of its own line. */
        val ownLine: Boolean,
    )

    private fun insertionPoint(file: PsiFile, block: PsiElement, statement: BlockStatement): Insertion {
        val text = file.text
        val stmtStart = statement.startOffset
        val lineStart = BloodRefactorText.lineStart(text, stmtStart)
        val beforeOnLine = text.substring(lineStart, stmtStart)
        if (beforeOnLine.isBlank()) {
            return Insertion(offset = lineStart, indent = beforeOnLine, ownLine = true)
        }
        // Inline block (`fn f() { a + b }`) or a statement after another statement on the same line.
        val lineIndent = BloodRefactorText.leadingIndentOfLine(text, block.textRange.startOffset)
        return Insertion(offset = stmtStart, indent = lineIndent + "    ", ownLine = false)
    }

    private fun buildPlan(
        file: PsiFile,
        validated: ValidatedExpression,
        requestedName: String?,
        replaceAdditional: Boolean,
    ): BuiltPlan {
        val source = file.text
        val block = validated.block
        val statement = validated.statement
        val insertion = insertionPoint(file, block, statement)
        val text = source

        // Every local the expression reads must be visible where the new `let` is inserted.
        validateFreeVariableVisibility(file, validated)

        val name = chooseName(file, validated, insertion, requestedName)
        val declText = "let $name = ${validated.text}"
        val insertionText = if (insertion.ownLine) {
            "${insertion.indent}$declText\n"
        } else {
            "$declText\n${insertion.indent}"
        }

        val edits = ArrayList<BloodTextEdit>()
        val replaced = ArrayList<TextRange>()
        edits.add(BloodTextEdit(TextRange(insertion.offset, insertion.offset), insertionText))
        edits.add(BloodTextEdit(TextRange(validated.startOffset, validated.endOffset), name))
        replaced.add(TextRange(validated.startOffset, validated.endOffset))

        val warnings = ArrayList<String>()
        var extraCount = 0
        if (replaceAdditional) {
            val extra = additionalOccurrences(
                file = file,
                block = block,
                statement = statement,
                expression = validated,
                chosenName = name,
                warnings = warnings,
            )
            for (range in extra) {
                if (range.startOffset == validated.startOffset && range.endOffset == validated.endOffset) continue
                edits.add(BloodTextEdit(range, name))
                replaced.add(range)
                extraCount++
            }
        }

        return BuiltPlan(
            name = name,
            declarationText = declText,
            edits = edits,
            replacedRanges = replaced,
            extraCount = extraCount,
            warnings = warnings,
        )
    }

    private fun validateFreeVariableVisibility(file: PsiFile, validated: ValidatedExpression) {
        val bloodFile = file as? BloodFile ?: return
        val model = BloodFileModel.get(bloodFile)
        val statement = validated.statement
        for (free in validated.freeVariables) {
            val atInsertion = model.resolveLocal(free.semanticName, statement.startOffset)
            if (atInsertion == null || atInsertion.element !== free.bindingElement) {
                throw BloodExtractionException(
                    "The expression uses `${free.semanticName}`, which is not visible where the `let` would be inserted. " +
                        "Extract it inside the scope that binds `${free.semanticName}` instead."
                )
            }
        }
    }

    private fun chooseName(
        file: PsiFile,
        validated: ValidatedExpression,
        insertion: Insertion,
        requestedName: String?,
    ): String {
        val bloodFile = file as? BloodFile
        val model = bloodFile?.let { BloodFileModel.get(it) }
        val localNamesInExpression = validated.freeVariables.map { it.semanticName }.toSet()
        val topLevelNames = model?.topLevel?.map { it.name }?.toSet() ?: emptySet()
        fun isUsed(candidate: String): Boolean {
            val semantic = BloodRefactorText.semanticName(candidate)
            if (semantic in topLevelNames) return true
            if (model != null) {
                if (model.resolveLocal(semantic, insertion.offset) != null) return true
                if (model.resolveLocal(semantic, validated.startOffset) != null) {
                    // A local binding named `candidate` is visible at the use site; choosing it
                    // would shadow or reuse that binding, which is not what the user expects.
                    return true
                }
                // Also avoid names that become visible right after the enclosing statement
                // (for example `let x = <expr>` when extracting into a binding called `x`).
                if (model.resolveLocal(semantic, validated.statement.endOffset) != null) return true
            }
            return false
        }
        if (requestedName != null) {
            if (!BloodRefactorText.isValidIdentifier(requestedName)) {
                throw BloodExtractionException(
                    "`$requestedName` is not a valid Blood identifier. Use a letter or `_` followed by letters, digits or `_`, or a raw identifier such as `r#type`."
                )
            }
            if (isUsed(requestedName)) {
                throw BloodExtractionException(
                    "A declaration named `$requestedName` is already visible here; choose another name."
                )
            }
            return requestedName
        }

        var base = suggestBaseName(validated, localNamesInExpression)
        if (base.isEmpty() || !BloodRefactorText.isValidIdentifier(base)) base = "value"
        var candidate = base
        var suffix = 1
        while (isUsed(candidate)) {
            candidate = "${base}_$suffix"
            suffix++
        }
        return candidate
    }

    private fun suggestBaseName(validated: ValidatedExpression, freeNames: Set<String>): String {
        val tokens = validated.tokens
        if (tokens.isEmpty()) return "value"
        // A simple path (`name`, `value.field`, `a.b.c`): use its last identifier.
        var allPath = true
        var lastIdentifier: String? = null
        for ((index, token) in tokens.withIndex()) {
            if (index % 2 == 0) {
                if (token.type !== T.IDENTIFIER) {
                    allPath = false
                    break
                }
                lastIdentifier = token.semanticText
            } else {
                if (token.type !== T.DOT) {
                    allPath = false
                    break
                }
            }
        }
        if (allPath && tokens.size % 2 == 1 && lastIdentifier != null) {
            val candidate = lastIdentifier
            if (BloodRefactorText.isValidIdentifier(candidate) && candidate !in freeNames &&
                candidate !in T.HARD_KEYWORDS
            ) {
                return candidate
            }
            return "value"
        }
        // A call expression: use the callee's last path segment plus `_result`.
        var depth = 0
        var firstParenIndex = -1
        for ((index, token) in tokens.withIndex()) {
            when (token.type) {
                T.LPAREN -> {
                    if (depth == 0) {
                        firstParenIndex = index
                        break
                    }
                    depth++
                }
                else -> {}
            }
        }
        if (firstParenIndex > 0) {
            val callee = tokens.subList(0, firstParenIndex)
            var calleeAllPath = true
            var calleeLast: String? = null
            for ((index, token) in callee.withIndex()) {
                if (index % 2 == 0) {
                    if (token.type !== T.IDENTIFIER) {
                        calleeAllPath = false
                        break
                    }
                    calleeLast = token.semanticText
                } else if (token.type !== T.DOT) {
                    calleeAllPath = false
                    break
                }
            }
            if (calleeAllPath && callee.size % 2 == 1 && calleeLast != null) {
                val candidate = "${calleeLast}_result"
                if (BloodRefactorText.isValidIdentifier(candidate) && candidate !in freeNames) return candidate
            }
        }
        return "value"
    }

    private fun additionalOccurrences(
        file: PsiFile,
        block: PsiElement,
        statement: BlockStatement,
        expression: ValidatedExpression,
        chosenName: String,
        warnings: MutableList<String>,
    ): List<TextRange> {
        val bloodFile = file as? BloodFile ?: return emptyList()
        val model = BloodFileModel.get(bloodFile)
        val source = file.text
        val exprText = expression.text
        val semanticName = BloodRefactorText.semanticName(chosenName)
        if (!isSideEffectFree(expression.tokens)) {
            warnings.add("Additional identical occurrences were not replaced because `${BloodRefactorText.snippet(source, expression.startOffset, expression.endOffset)}` may have side effects.")
            return emptyList()
        }
        val blockEnd = block.textRange.endOffset
        val searchStart = statement.startOffset
        val result = ArrayList<TextRange>()
        var pos = searchStart
        while (pos < blockEnd) {
            val found = source.indexOf(exprText, pos)
            if (found < 0 || found + exprText.length > blockEnd) break
            val end = found + exprText.length
            pos = found + 1
            if (found == expression.startOffset && end == expression.endOffset) continue
            if (found < expression.endOffset && end > expression.startOffset) continue
            if (!isSafeCandidate(file, block, model, found, end, exprText, expression, semanticName)) continue
            result.add(TextRange(found, end))
        }
        return result
    }

    private fun isSafeCandidate(
        file: PsiFile,
        block: PsiElement,
        model: BloodFileModel,
        start: Int,
        end: Int,
        exprText: String,
        expression: ValidatedExpression,
        chosenName: String,
    ): Boolean {
        val source = file.text
        if (start < 0 || end > source.length) return false
        val startLeaf = file.findElementAt(start) ?: return false
        val endLeaf = file.findElementAt(end - 1) ?: return false
        if (startLeaf.textRange.startOffset != start) return false
        if (endLeaf.textRange.endOffset != end) return false
        val tokens = BloodRefactorText.tokensIn(file, start, end)
        if (tokens.isEmpty() || tokens.any { it.isComment }) return false
        if (tokens.any { BloodRefactorText.isInsideDeclarationName(it.leaf, file) }) return false
        // Candidate must sit at the same block level (not in a nested block/closure/arm/while condition).
        val candidateBlock = BloodSelectionAnalyzer.enclosingBlock(file, start, end) ?: return false
        if (candidateBlock !== block) return false
        val firstLeaf = tokens.first().leaf
        BloodSelectionAnalyzer.nestedControlReason(firstLeaf, block)?.let { return false }
        val prev = BloodRefactorText.prevSignificantLeaf(firstLeaf)
        if (prev != null && prev.node?.elementType === T.DOT) return false
        val next = BloodRefactorText.nextSignificantLeaf(tokens.last().leaf)
        if (next != null) {
            val nextType = next.node?.elementType
            if (BloodTokenRules.isAssignmentOperator(nextType ?: T.BAD_CHARACTER)) return false
            if (nextType === T.LPAREN && next.textRange.startOffset == end) return false
            if (nextType === T.LT && next.textRange.startOffset == end) return false
        }
        // The new binding must not be shadowed at the candidate.
        if (model.resolveLocal(chosenName, start) != null) return false
        // Free local variables of the expression must bind to the same declarations at the candidate.
        for (free in expression.freeVariables) {
            val atCandidate = model.resolveLocal(free.semanticName, start)
            if (atCandidate == null || atCandidate.element !== free.bindingElement) return false
        }
        // The candidate token text must equal the selected expression's token text.
        val candidateText = source.substring(start, end)
        if (candidateText != exprText) return false
        return true
    }

    private fun isSideEffectFree(tokens: List<BloodToken>): Boolean {
        val allowedTypes = setOf(
            T.IDENTIFIER, T.INTEGER, T.FLOAT, T.CHAR, T.STRING, T.RAW_STRING, T.BLOCK_STRING,
            T.BYTE_STRING, T.C_STRING, T.LPAREN, T.RPAREN, T.LBRACKET, T.RBRACKET, T.DOT,
            T.PLUS, T.MINUS, T.STAR, T.SLASH, T.PERCENT, T.AMP, T.AMPAMP, T.PIPE, T.PIPE_PIPE,
            T.CARET, T.SHL, T.SHR, T.EQEQ, T.NEQ, T.LT, T.LE, T.GT, T.GE, T.BANG, T.TILDE,
        ) + BloodTokenRules.STRING_PIECE_TYPES
        for (i in tokens.indices) {
            val token = tokens[i]
            if (token.isComment) return false
            if (token.type === T.KEYWORD) {
                if (token.text !in setOf("true", "false", "self", "Self")) return false
                continue
            }
            if (token.type !in allowedTypes) return false
            if (BloodRefactorText.isInsideContextualKeyword(token.leaf)) return false
            if (token.type === T.IDENTIFIER) {
                // A call (including generic calls) may have side effects.
                val next = BloodRefactorText.nextSignificantLeaf(token.leaf)
                if (next != null) {
                    val nextType = next.node?.elementType
                    if ((nextType === T.LPAREN || nextType === T.LT) &&
                        next.textRange.startOffset == token.endOffset
                    ) return false
                }
            }
        }
        return true
    }
}
