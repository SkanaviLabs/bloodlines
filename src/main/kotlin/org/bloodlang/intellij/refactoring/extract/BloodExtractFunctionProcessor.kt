package org.bloodlang.intellij.refactoring.extract

import com.intellij.openapi.application.ReadAction
import com.intellij.openapi.project.Project
import com.intellij.openapi.util.TextRange
import com.intellij.psi.PsiElement
import com.intellij.psi.PsiFile
import com.intellij.psi.tree.IElementType
import org.bloodlang.intellij.BloodTypes as T
import org.bloodlang.intellij.psi.BloodFile
import org.bloodlang.intellij.resolve.BloodFileModel
import org.bloodlang.intellij.resolve.BloodProjectIndex

enum class ExtractFunctionMode { EXPRESSION, STATEMENTS }

data class ExtractedParameter(
    /** Spelling used in the generated signature (keeps `r#` for raw identifiers). */
    val name: String,
    /** Explicit declared type text, or null when no type annotation was available. */
    val typeText: String?,
)

/** Result of a headless Extract Function invocation. */
sealed class ExtractFunctionResult {
    data class Success(
        val name: String,
        /** Name as declared/called (for companions this includes the owner prefix, e.g. `Line.helper`). */
        val qualifiedName: String,
        val functionText: String,
        val callText: String,
        val parameters: List<ExtractedParameter>,
        val returnType: String?,
        val mode: ExtractFunctionMode,
        /** Original document range replaced by the call. */
        val replacedRange: TextRange,
        /** Offset in the original document where the generated function was inserted. */
        val insertedOffset: Int,
        val warnings: List<String>,
    ) : ExtractFunctionResult()

    data class Failure(val message: String) : ExtractFunctionResult()
}

/**
 * Headless, test-friendly Extract Function refactoring for Blood.
 *
 * * An expression selection is replaced by a call and the expression becomes
 *   the body of the new function. Local variables it reads become parameters.
 * * A selection of complete statements becomes a new function containing those
 *   statements. If one selected `let` binding is used after the selection, the
 *   function returns it and the selection is replaced by `let name = call(...)`.
 * * Inside a companion declaration (`fn Line.price(l: Line)`) the helper is
 *   generated as a companion of the same owner (`fn Line.helper(...)`) and
 *   called as `Line.helper(...)`; otherwise a top-level `fn` is generated after
 *   the enclosing top-level item in the same namespace.
 *
 * Code that cannot be moved safely (control-flow escapes, assignments to
 * outer locals, implicit `self`, type parameters, multiple escaping bindings)
 * is rejected with a clear message instead of producing broken code.
 */
class BloodExtractFunctionProcessor(private val project: Project) {

    private sealed class PlanOutcome {
        data class Failure(val message: String) : PlanOutcome()
        class Planned(val plan: BuiltPlan) : PlanOutcome()
    }

    private class BuiltPlan(
        val name: String,
        val qualifiedName: String,
        val functionText: String,
        val callText: String,
        val parameters: List<ExtractedParameter>,
        val returnType: String?,
        val mode: ExtractFunctionMode,
        val edits: List<BloodTextEdit>,
        val replacedRange: TextRange,
        val insertedOffset: Int,
        val warnings: List<String>,
    )

    fun extractFunction(
        file: PsiFile,
        selection: TextRange,
        name: String? = null,
    ): ExtractFunctionResult {
        if (!BloodRefactorText.isBloodFile(file)) {
            return ExtractFunctionResult.Failure("Extract Function is only available for Blood files.")
        }
        val outcome = ReadAction.compute<PlanOutcome, RuntimeException> {
            planOutcome(file, selection, name)
        }
        return when (outcome) {
            is PlanOutcome.Failure -> ExtractFunctionResult.Failure(outcome.message)
            is PlanOutcome.Planned -> {
                val plan = outcome.plan
                val applied = BloodRefactorText.applyEdits(project, "Extract Function", file, plan.edits)
                if (!applied) {
                    ExtractFunctionResult.Failure("Could not edit ${file.name}: the document is not editable.")
                } else {
                    ExtractFunctionResult.Success(
                        name = plan.name,
                        qualifiedName = plan.qualifiedName,
                        functionText = plan.functionText,
                        callText = plan.callText,
                        parameters = plan.parameters,
                        returnType = plan.returnType,
                        mode = plan.mode,
                        replacedRange = plan.replacedRange,
                        insertedOffset = plan.insertedOffset,
                        warnings = plan.warnings,
                    )
                }
            }
        }
    }

    fun canExtract(file: PsiFile, selection: TextRange): Boolean {
        if (!BloodRefactorText.isBloodFile(file)) return false
        return ReadAction.compute<Boolean, RuntimeException> {
            try {
                buildPlan(file, selection, null)
                true
            } catch (e: BloodExtractionException) {
                false
            }
        }
    }

    /** Returns the function name [extractFunction] would choose, or null. */
    fun suggestName(file: PsiFile, selection: TextRange): String? {
        if (!BloodRefactorText.isBloodFile(file)) return null
        return ReadAction.compute<String?, RuntimeException> {
            try {
                buildPlan(file, selection, null).name
            } catch (e: BloodExtractionException) {
                null
            }
        }
    }

    private fun planOutcome(file: PsiFile, selection: TextRange, requestedName: String?): PlanOutcome {
        return try {
            PlanOutcome.Planned(buildPlan(file, selection, requestedName))
        } catch (e: BloodExtractionException) {
            PlanOutcome.Failure(e.message ?: "Cannot extract this selection.")
        }
    }

    // ------------------------------------------------------------------
    // Planning
    // ------------------------------------------------------------------

    private fun buildPlan(file: PsiFile, rawSelection: TextRange, requestedName: String?): BuiltPlan {
        val normalized = BloodSelectionAnalyzer.normalizeSelection(file, rawSelection)
        val clamped = clampTrailingCommentForFunction(file, normalized)
        val mode = detectMode(file, clamped)
        return when (mode) {
            ExtractFunctionMode.EXPRESSION -> buildExpressionPlan(file, clamped, requestedName)
            ExtractFunctionMode.STATEMENTS -> buildStatementPlan(file, clamped, requestedName)
        }
    }

    private fun clampTrailingCommentForFunction(file: PsiFile, selection: TextRange): TextRange {
        val source = file.text
        val endLeaf = file.findElementAt(selection.endOffset - 1) ?: return selection
        if (!BloodRefactorText.isCommentLeaf(endLeaf)) return selection
        var end = endLeaf.textRange.startOffset
        while (end > selection.startOffset && source[end - 1].isWhitespace()) end--
        return if (end > selection.startOffset) TextRange(selection.startOffset, end) else selection
    }

    private fun detectMode(file: PsiFile, selection: TextRange): ExtractFunctionMode {
        val block = BloodSelectionAnalyzer.enclosingBlock(file, selection.startOffset, selection.endOffset)
            ?: return ExtractFunctionMode.EXPRESSION
        val statements = BloodBlockStatements.statements(block)
        val containing = statements.filter {
            it.endOffset > selection.startOffset && it.startOffset < selection.endOffset
        }
        if (containing.isNotEmpty()) {
            val first = containing.first()
            val last = containing.last()
            if (selection.startOffset == first.startOffset && selection.endOffset == last.endOffset) {
                return ExtractFunctionMode.STATEMENTS
            }
        }
        return ExtractFunctionMode.EXPRESSION
    }

    private class ExtractionContext(
        val topLevel: PsiElement,
        val ownerSegments: List<String>,
        val isCompanion: Boolean,
    )

    private fun extractionContext(file: PsiFile, offset: Int): ExtractionContext {
        val source = file.text
        val leaf = file.findElementAt(offset)
            ?: throw BloodExtractionException("The selection is not inside a Blood declaration.")
        var topLevel: PsiElement = leaf
        while (topLevel.parent != null && topLevel.parent !== file) {
            topLevel = topLevel.parent
        }
        if (topLevel === file) {
            throw BloodExtractionException("The selection is not inside a top-level declaration.")
        }
        val kind = topLevel.node?.elementType
        if (kind === T.NAMESPACE_DECL || kind === T.ATTRIBUTE) {
            throw BloodExtractionException("The selection is not inside a function or declaration body.")
        }
        val ownerSegments = companionOwnerSegments(topLevel)
        val isCompanion = kind === T.FN_DECL && ownerSegments.isNotEmpty()
        return ExtractionContext(topLevel, ownerSegments, isCompanion)
    }

    private fun companionOwnerSegments(topLevel: PsiElement): List<String> {
        val kind = topLevel.node?.elementType
        if (kind !in T.TOP_LEVEL_NAMED_TYPES) return emptyList()
        val nameNode = topLevel.node?.findChildByType(T.NAME) ?: return emptyList()
        val result = ArrayList<String>()
        var child = topLevel.node?.firstChildNode
        while (child != null && child !== nameNode) {
            if (child.elementType === T.REFERENCE_EXPR) {
                result.add(T.semanticName(child.text))
            }
            child = child.treeNext
        }
        return result
    }

    private fun chooseFunctionName(
        file: PsiFile,
        selectionStart: Int,
        requestedName: String?,
        context: ExtractionContext,
        ownerSegments: List<String>,
    ): String {
        val bloodFile = file as? BloodFile
        val model = bloodFile?.let { BloodFileModel.get(it) }
        val snapshot = if (bloodFile != null) {
            try {
                BloodProjectIndex.getInstance(project).snapshot()
            } catch (e: RuntimeException) {
                null
            }
        } else null
        val namespaceAtSelection = model?.namespaceAt(selectionStart) ?: ""
        fun isUsed(candidate: String): Boolean {
            if (model != null && model.resolveLocal(candidate, selectionStart) != null) return true
            if (model != null) {
                val collisionInFile = model.topLevel.any { decl ->
                    if (context.isCompanion) {
                        decl.name == candidate && decl.ownerSegments == ownerSegments
                    } else {
                        decl.name == candidate && decl.ownerSegments.isEmpty()
                    }
                }
                if (collisionInFile) return true
            }
            if (snapshot != null) {
                val candidates = snapshot.byName[candidate].orEmpty()
                val collision = candidates.any { decl ->
                    if (context.isCompanion) {
                        decl.namespace == namespaceAtSelection && decl.ownerSegments == ownerSegments
                    } else {
                        decl.namespace == namespaceAtSelection && decl.ownerSegments.isEmpty()
                    }
                }
                if (collision) return true
            }
            return false
        }
        if (requestedName != null) {
            val bareName = if (requestedName.contains('.')) {
                throw BloodExtractionException(
                    "Enter a plain function name such as `helper`; companion owner paths are selected from context."
                )
            } else requestedName
            if (!BloodRefactorText.isValidIdentifier(bareName)) {
                throw BloodExtractionException(
                    "`$bareName` is not a valid Blood identifier. Use a letter or `_` followed by letters, digits or `_`, or a raw identifier such as `r#type`."
                )
            }
            if (isUsed(bareName)) {
                throw BloodExtractionException(
                    "A declaration named `${if (context.isCompanion) ownerSegments.joinToString(".") + "." else ""}$bareName` already exists here; choose another name."
                )
            }
            return bareName
        }
        var candidate = "extracted"
        var suffix = 1
        while (isUsed(candidate)) {
            candidate = "extracted_$suffix"
            suffix++
        }
        return candidate
    }

    private fun buildFunctionText(
        declName: String,
        parameters: List<ExtractedParameter>,
        returnType: String?,
        bodyText: String,
        tokens: List<BloodToken>,
        escapingBindingName: String?,
        indentSubsequentLines: Boolean = false,
    ): String {
        val paramsText = parameters.joinToString(", ") { param ->
            if (param.typeText != null) "${param.name}: ${param.typeText}" else param.name
        }
        val header = buildString {
            append("fn ").append(declName).append('(').append(paramsText).append(')')
            if (returnType != null) append(" -> ").append(returnType)
            append(" {")
        }
        val dedented = dedentBodyIfSafe(bodyText, tokens)
        val body = StringBuilder()
        if (indentSubsequentLines) {
            body.append(dedented.split('\n').joinToString("\n") { line -> if (line.isEmpty()) line else "    $line" })
        } else {
            body.append("    ").append(dedented)
        }
        if (escapingBindingName != null) {
            if (!body.endsWith("\n")) body.append('\n')
            body.append("    ").append(escapingBindingName)
        }
        return "$header\n$body\n}"
    }

    /**
     * Removes a common leading indentation from moved statement text when it is
     * safe: multi-line string/raw tokens keep every byte of their content, so
     * dedenting is skipped whenever any token spans lines.
     */
    private fun dedentBodyIfSafe(bodyText: String, tokens: List<BloodToken>): String {
        if (tokens.any { it.text.contains('\n') }) return bodyText
        if (!bodyText.contains('\n')) return bodyText
        val lines = bodyText.split('\n')
        val nonEmpty = lines.filter { it.isNotBlank() }
        val minIndent = nonEmpty.minOfOrNull { line ->
            var i = 0
            while (i < line.length && (line[i] == ' ' || line[i] == '\t')) i++
            i
        } ?: 0
        if (minIndent == 0) return bodyText
        return lines.joinToString("\n") { line ->
            if (line.length >= minIndent && line.substring(0, minIndent).all { it == ' ' || it == '\t' }) {
                line.substring(minIndent)
            } else line
        }
    }

    private fun insertionEditForTopLevel(file: PsiFile, context: ExtractionContext, functionText: String): BloodTextEdit {
        val source = file.text
        val topEnd = context.topLevel.textRange.endOffset
        val lineEnd = BloodRefactorText.lineEnd(source, topEnd)
        val rest = source.substring(topEnd.coerceAtMost(lineEnd), lineEnd)
        val restTrimmed = rest.trimStart()
        val hasOnlyTriviaRest = restTrimmed.isEmpty() || restTrimmed.startsWith("//")
        return if (hasOnlyTriviaRest) {
            val insertion = "\n\n$functionText"
            if (lineEnd < source.length && source[lineEnd] == '\n') {
                BloodTextEdit(TextRange(lineEnd, lineEnd), insertion)
            } else {
                // Keep the file's no-trailing-newline style at EOF.
                BloodTextEdit(TextRange(lineEnd, lineEnd), insertion)
            }
        } else {
            BloodTextEdit(TextRange(topEnd, topEnd), "\n\n$functionText\n")
        }
    }

    private fun semicolonSuffixIfNeeded(file: PsiFile, replacementEnd: Int): String {
        val source = file.text
        val lineEnd = BloodRefactorText.lineEnd(source, replacementEnd)
        val tail = source.substring(replacementEnd.coerceAtMost(lineEnd), lineEnd).trimStart()
        if (tail.isEmpty()) return ""
        if (tail.startsWith("//") || tail.startsWith("}")) return ""
        return ";"
    }

    private fun callArguments(parameters: List<ExtractedParameter>): String =
        parameters.joinToString(", ") { it.name }

    // ------------------------------------------------------------------
    // Expression mode
    // ------------------------------------------------------------------

    private fun buildExpressionPlan(file: PsiFile, selection: TextRange, requestedName: String?): BuiltPlan {
        val validated = BloodSelectionAnalyzer.validateExpression(file, selection)
        val tokens = validated.tokens
        val source = file.text

        validateMovableCode(file, validated.startOffset, validated.endOffset, tokens)
        val freeVars = BloodSelectionAnalyzer.collectFreeVariables(
            file, validated.startOffset, validated.endOffset, forFunction = true,
        )

        val context = extractionContext(file, validated.startOffset)
        val name = chooseFunctionName(file, validated.startOffset, requestedName, context, context.ownerSegments)
        val declName = if (context.isCompanion) context.ownerSegments.joinToString(".") + "." + name else name
        val callName = declName

        val warnings = ArrayList<String>()
        val parameters = freeVars.map { free ->
            if (free.typeText == null) {
                warnings.add("Could not determine the type of parameter `${free.semanticName}`; it was emitted without a type annotation.")
            }
            ExtractedParameter(free.sourceName, free.typeText)
        }

        var returnType = BloodTypeInference.inferTypeOfRange(file, validated.startOffset, validated.endOffset, tokens)
        if (returnType == null && isWholeTailStatement(validated) && isFunctionBodyBlock(validated.block)) {
            returnType = BloodTypeInference.enclosingFunctionReturnType(file, validated.block)
        }
        if (returnType == null) {
            warnings.add("Could not infer the return type; the extracted function was emitted without a `->` return type.")
        }
        rejectTypeParametersInSignatures(file, validated.startOffset, parameters, returnType)

        val bodyText = source.substring(validated.startOffset, validated.endOffset)
        val functionText = buildFunctionText(declName, parameters, returnType, bodyText, tokens, null)
        val callText = "$callName(${callArguments(parameters)})"
        val insertion = insertionEditForTopLevel(file, context, functionText)
        val replacement = BloodTextEdit(TextRange(validated.startOffset, validated.endOffset), callText)

        return BuiltPlan(
            name = name,
            qualifiedName = declName,
            functionText = functionText,
            callText = callText,
            parameters = parameters,
            returnType = returnType,
            mode = ExtractFunctionMode.EXPRESSION,
            edits = listOf(insertion, replacement),
            replacedRange = TextRange(validated.startOffset, validated.endOffset),
            insertedOffset = insertion.range.startOffset,
            warnings = warnings,
        )
    }

    private fun isWholeTailStatement(validated: ValidatedExpression): Boolean {
        val stmt = validated.statement
        return validated.startOffset == stmt.startOffset && validated.endOffset == stmt.endOffset
    }

    private fun isFunctionBodyBlock(block: PsiElement): Boolean {
        val decl = block.parent ?: return false
        val kind = decl.node?.elementType
        if (kind !== T.FN_DECL && kind !== T.OP_DECL) return false
        // The body block is the first direct BLOCK child of the function/operation.
        var child = decl.node?.firstChildNode
        while (child != null) {
            if (child.elementType === T.BLOCK) return child.psi === block
            child = child.treeNext
        }
        return false
    }

    // ------------------------------------------------------------------
    // Statement mode
    // ------------------------------------------------------------------

    private class DeclaredBinding(
        val binder: PsiElement,
        val letDecl: PsiElement,
        val semanticName: String,
        val sourceName: String,
        val typeText: String?,
        val initializerStart: Int,
        val initializerEnd: Int,
    )

    private fun buildStatementPlan(file: PsiFile, selection: TextRange, requestedName: String?): BuiltPlan {
        val validated = BloodSelectionAnalyzer.validateStatements(file, selection)
        val block = validated.block
        val source = file.text
        val tokens = BloodRefactorText.tokensIn(file, validated.startOffset, validated.endOffset)

        validateMovableCode(file, validated.startOffset, validated.endOffset, tokens)
        rejectLetElseStatements(file, validated)
        rejectComplexLetPatterns(file, validated)

        val freeVars = BloodSelectionAnalyzer.collectFreeVariables(
            file, validated.startOffset, validated.endOffset, forFunction = true,
        )

        val context = extractionContext(file, validated.startOffset)
        val name = chooseFunctionName(file, validated.startOffset, requestedName, context, context.ownerSegments)
        val declName = if (context.isCompanion) context.ownerSegments.joinToString(".") + "." + name else name
        val callName = declName

        val warnings = ArrayList<String>()
        val parameters = freeVars.map { free ->
            if (free.typeText == null) {
                warnings.add("Could not determine the type of parameter `${free.semanticName}`; it was emitted without a type annotation.")
            }
            ExtractedParameter(free.sourceName, free.typeText)
        }

        val declaredBindings = collectDeclaredLetBindings(file, validated)
        val escaping = escapingBindings(file, validated, declaredBindings)
        if (escaping.size > 1) {
            val names = escaping.joinToString(", ") { "`${it.semanticName}`" }
            throw BloodExtractionException(
                "The selected statements define $names, which are all used after the selection. " +
                    "Extract a smaller selection so at most one variable has to be returned."
            )
        }

        val escapingBinding = escaping.singleOrNull()
        var returnType: String? = null
        var replacementText: String
        var escapingNameForBody: String? = null
        val blockStatements = BloodBlockStatements.statements(block)
        val lastStatement = validated.statements.last()
        val isTail = blockStatements.lastOrNull()?.let {
            it.startOffset == lastStatement.startOffset && it.endOffset == lastStatement.endOffset
        } ?: false
        val endsWithSemicolon = tokens.lastOrNull()?.type === T.SEMICOLON

        if (escapingBinding != null) {
            if (!isSimpleLetBindingOfSelectedStatement(escapingBinding, validated)) {
                throw BloodExtractionException(
                    "`${escapingBinding.semanticName}` is used after the selected statements but is not declared by a simple " +
                        "`let` statement inside the selection, so it cannot be returned from the extracted function."
                )
            }
            escapingNameForBody = escapingBinding.sourceName
            returnType = escapingBinding.typeText ?: BloodTypeInference.inferTypeOfRange(
                file,
                escapingBinding.initializerStart,
                escapingBinding.initializerEnd,
                BloodRefactorText.tokensIn(file, escapingBinding.initializerStart, escapingBinding.initializerEnd),
            )
            if (returnType == null) {
                warnings.add("Could not infer the return type for `${escapingBinding.semanticName}`; the extracted function was emitted without a `->` return type.")
            }
            val typeAnnotation = escapingBinding.typeText?.let { ": $it" } ?: ""
            replacementText = "let ${escapingBinding.sourceName}$typeAnnotation = $callName(${callArguments(parameters)})"
        } else {
            val lastIsValue = isTail && !endsWithSemicolon && statementProducesValue(file, lastStatement)
            if (lastIsValue) {
                val lastTokens = BloodRefactorText.tokensIn(file, lastStatement.startOffset, lastStatement.endOffset)
                returnType = BloodTypeInference.inferTypeOfRange(file, lastStatement.startOffset, lastStatement.endOffset, lastTokens)
                if (returnType == null && isFunctionBodyBlock(block)) {
                    returnType = BloodTypeInference.enclosingFunctionReturnType(file, block)
                }
                if (returnType == null) {
                    warnings.add("Could not infer the return type; the extracted function was emitted without a `->` return type.")
                }
            }
            replacementText = "$callName(${callArguments(parameters)})"
        }

        if (!replacementText.endsWith(";")) {
            replacementText += semicolonSuffixIfNeeded(file, validated.endOffset)
        }

        rejectTypeParametersInSignatures(file, validated.startOffset, parameters, returnType)

        val bodyText = prepareStatementBody(file, source, validated, tokens)
        val indentSubsequent = !tokens.any { it.text.contains('\n') }
        val functionText = buildFunctionText(
            declName, parameters, returnType, bodyText, tokens, escapingNameForBody,
            indentSubsequentLines = indentSubsequent,
        )
        val insertion = insertionEditForTopLevel(file, context, functionText)
        val replacement = BloodTextEdit(TextRange(validated.startOffset, validated.endOffset), replacementText)

        return BuiltPlan(
            name = name,
            qualifiedName = declName,
            functionText = functionText,
            callText = "$callName(${callArguments(parameters)})",
            parameters = parameters,
            returnType = returnType,
            mode = ExtractFunctionMode.STATEMENTS,
            edits = listOf(insertion, replacement),
            replacedRange = TextRange(validated.startOffset, validated.endOffset),
            insertedOffset = insertion.range.startOffset,
            warnings = warnings,
        )
    }

    /**
     * Removes the indentation of the first selected line from subsequent lines
     * so moved statements are not double-indented. Multi-line block/raw string
     * tokens are never re-indented (their content is preserved byte-for-byte).
     */
    private fun prepareStatementBody(
        file: PsiFile,
        source: String,
        validated: ValidatedStatementSelection,
        tokens: List<BloodToken>,
    ): String {
        val raw = source.substring(validated.startOffset, validated.endOffset)
        if (!raw.contains('\n')) return raw
        if (tokens.any { it.text.contains('\n') }) return raw
        val baseIndent = BloodRefactorText.leadingIndentOfLine(source, validated.startOffset)
        if (baseIndent.isEmpty()) return raw
        val lines = raw.split('\n')
        return lines.mapIndexed { index, line ->
            if (index == 0) line
            else if (line.startsWith(baseIndent)) line.substring(baseIndent.length) else line
        }.joinToString("\n")
    }

    /** Destructuring/pattern `let` statements are rejected so their binders cannot silently escape. */
    private fun rejectComplexLetPatterns(file: PsiFile, validated: ValidatedStatementSelection) {
        val seen = HashSet<PsiElement>()
        val tokens = BloodRefactorText.tokensIn(file, validated.startOffset, validated.endOffset)
        for (token in tokens) {
            if (token.isComment) continue
            var current: PsiElement? = token.leaf
            while (current != null && current !== validated.block && current !is PsiFile) {
                if (current.node?.elementType === T.LET_DECL && seen.add(current)) {
                    var count = 0
                    var binderParentMismatch = false
                    fun countBinders(element: PsiElement) {
                        var child = element.node?.firstChildNode
                        while (child != null) {
                            if (child.elementType === T.BINDER) {
                                count++
                                if (child.psi.parent !== element) binderParentMismatch = true
                            }
                            if (child.firstChildNode != null) countBinders(child.psi)
                            child = child.treeNext
                        }
                    }
                    countBinders(current)
                    if (count != 1 || binderParentMismatch) {
                        throw BloodExtractionException(
                            "The selection contains a destructuring or pattern `let` binding; " +
                                "extract a simpler statement range so the bindings stay in the enclosing block."
                        )
                    }
                }
                current = current.parent
            }
        }
    }

    private fun rejectLetElseStatements(file: PsiFile, validated: ValidatedStatementSelection) {
        val source = file.text
        for (statement in validated.statements) {
            val leaf = file.findElementAt(statement.startOffset) ?: continue
            val letDecl = if (leaf.node?.elementType == T.LET_DECL) {
                leaf
            } else if (leaf.parent?.node?.elementType == T.LET_DECL) {
                leaf.parent
            } else null
            if (letDecl != null) {
                val tokens = BloodRefactorText.tokensIn(letDecl, letDecl.textRange.startOffset, letDecl.textRange.endOffset)
                if (tokens.any { it.type === T.KEYWORD && it.text == "else" }) {
                    throw BloodExtractionException(
                        "The selected `let ... else` statement cannot be extracted: its `else` branch would move into the helper."
                    )
                }
            }
        }
    }

    private fun collectDeclaredLetBindings(file: PsiFile, validated: ValidatedStatementSelection): List<DeclaredBinding> {
        val source = file.text
        val seen = HashSet<PsiElement>()
        val result = ArrayList<DeclaredBinding>()
        val tokens = BloodRefactorText.tokensIn(file, validated.startOffset, validated.endOffset)
        for (token in tokens) {
            if (token.isComment) continue
            var current: PsiElement? = token.leaf
            while (current != null && current !== validated.block && current !is PsiFile) {
                if (current.node?.elementType === T.BINDER && seen.add(current)) {
                    val letDecl = current.parent
                    if (letDecl != null && letDecl.node?.elementType === T.LET_DECL) {
                        val name = letName(current)
                        if (name != null && isSimpleLetBinder(letDecl, current)) {
                            val eq = letDecl.node?.findChildByType(T.EQ)
                            val initStart = if (eq != null) eq.startOffset + eq.textLength else letDecl.textRange.endOffset
                            val initEnd = letDecl.textRange.endOffset
                            val binderType = BloodSelectionAnalyzer.declaredTypeText(current)
                            result.add(
                                DeclaredBinding(
                                    binder = current,
                                    letDecl = letDecl,
                                    semanticName = T.semanticName(name),
                                    sourceName = name,
                                    typeText = binderType,
                                    initializerStart = initStart,
                                    initializerEnd = initEnd,
                                )
                            )
                        }
                    }
                }
                current = current.parent
            }
        }
        // Ensure the initializer ranges are valid for the file text.
        return result.filter { it.initializerStart <= it.initializerEnd && it.initializerEnd <= source.length }
    }

    private fun letName(binder: PsiElement): String? {
        val nameNode = binder.node?.findChildByType(T.NAME)
        val leaf = nameNode?.findChildByType(T.IDENTIFIER)?.psi
            ?: nameNode?.firstChildNode?.psi
            ?: binder.node?.findChildByType(T.IDENTIFIER)?.psi
            ?: return null
        val text = leaf.text
        return text.takeIf { BloodRefactorText.semanticName(it).isNotEmpty() }
    }

    private fun isSimpleLetBinder(letDecl: PsiElement, binder: PsiElement): Boolean {
        // A simple `let name = ...` has exactly one BINDER descendant and its name is a NAME child.
        var count = 0
        fun countBinders(element: PsiElement) {
            var child = element.node?.firstChildNode
            while (child != null) {
                if (child.elementType === T.BINDER) count++
                if (child.firstChildNode != null) countBinders(child.psi)
                child = child.treeNext
            }
        }
        countBinders(letDecl)
        if (count != 1) return false
        return binder.parent === letDecl
    }

    private fun escapingBindings(
        file: PsiFile,
        validated: ValidatedStatementSelection,
        declared: List<DeclaredBinding>,
    ): List<DeclaredBinding> {
        if (declared.isEmpty()) return emptyList()
        val bloodFile = file as? BloodFile ?: return emptyList()
        val model = BloodFileModel.get(bloodFile)
        val tokensAfter = ArrayList<Pair<String, Int>>()
        val source = file.text
        val tailTokens = BloodRefactorText.tokensIn(file, validated.endOffset, source.length)
        for (token in tailTokens) {
            when (token.type) {
                T.IDENTIFIER -> {
                    if (token.text.startsWith("r#")) {
                        tokensAfter.add(token.semanticText to token.startOffset)
                    } else if (token.text !in T.HARD_KEYWORDS) {
                        tokensAfter.add(token.semanticText to token.startOffset)
                    }
                }
                T.STRING, T.BLOCK_STRING -> {
                    tokensAfter.addAll(BloodSelectionAnalyzer.interpolationReferences(token))
                }
                else -> {}
            }
        }
        val escaping = LinkedHashSet<DeclaredBinding>()
        for ((name, offset) in tokensAfter) {
            val binding = model.resolveLocal(name, offset) ?: continue
            if (binding.element.textRange.startOffset < validated.startOffset ||
                binding.element.textRange.endOffset > validated.endOffset
            ) continue
            declared.firstOrNull { it.binder === binding.element }?.let { escaping.add(it) }
        }
        return escaping.toList()
    }

    private fun isSimpleLetBindingOfSelectedStatement(
        binding: DeclaredBinding,
        validated: ValidatedStatementSelection,
    ): Boolean {
        return validated.statements.any {
            it.startOffset == binding.letDecl.textRange.startOffset && it.endOffset == binding.letDecl.textRange.endOffset
        }
    }

    private fun statementProducesValue(file: PsiFile, statement: BlockStatement): Boolean {
        val tokens = BloodRefactorText.tokensIn(file, statement.startOffset, statement.endOffset)
        val first = tokens.firstOrNull() ?: return false
        if (first.type === T.FAT_ARROW) return false
        // `let`, assignments, and `defer`/`errdefer` statements do not yield the block value.
        val firstLeaf = first.leaf
        if (firstLeaf.node?.elementType === T.LET_DECL || firstLeaf.parent?.node?.elementType === T.LET_DECL) return false
        if (first.type === T.KEYWORD && first.text in setOf("let", "defer", "errdefer")) return false
        if (BloodRefactorText.isInsideContextualKeyword(firstLeaf) && first.text in setOf("defer", "errdefer")) return false
        // An assignment at the top level of the statement (`x = ...`, `x += ...`) is not a value.
        var depth = 0
        for (i in tokens.indices) {
            val token = tokens[i]
            when (token.type) {
                T.LPAREN, T.LBRACKET, T.LBRACE -> depth++
                T.RPAREN, T.RBRACKET, T.RBRACE -> if (depth > 0) depth--
                else -> {}
            }
            if (depth == 0 && BloodTokenRules.isAssignmentOperator(token.type)) {
                // `let` handled above; any top-level assignment makes this a statement, not a value expression.
                return false
            }
        }
        // A declaration-like first token (`let` composite) does not produce a value.
        if (statement.text.trimStart().startsWith("let ")) return false
        return true
    }

    // ------------------------------------------------------------------
    // Shared safety validation
    // ------------------------------------------------------------------

    /**
     * Refuses to emit helper signatures whose type annotations mention a type
     * parameter of the enclosing declaration: the helper is generated at top
     * level (or as a companion) and would not have that type parameter in scope.
     */
    private fun rejectTypeParametersInSignatures(
        file: PsiFile,
        offset: Int,
        parameters: List<ExtractedParameter>,
        returnType: String?,
    ) {
        val bloodFile = file as? BloodFile ?: return
        val model = BloodFileModel.get(bloodFile)
        val typeTexts = ArrayList<String>()
        parameters.forEach { param -> param.typeText?.let { typeTexts.add(it) } }
        returnType?.let { typeTexts.add(it) }
        val identifier = Regex("[A-Za-z_][A-Za-z0-9_]*")
        for (text in typeTexts) {
            for (match in identifier.findAll(text)) {
                val name = match.value
                val binding = model.resolveLocal(name, offset) ?: continue
                if (binding.kind === T.TYPE_PARAM || binding.element.node?.elementType === T.TYPE_PARAM) {
                    throw BloodExtractionException(
                        "The extracted signature would reference the enclosing type parameter `$name`, " +
                            "which is not in scope for a top-level or companion helper function. " +
                            "Select code that does not depend on type parameters."
                    )
                }
            }
        }
    }

    private fun validateMovableCode(file: PsiFile, start: Int, end: Int, tokens: List<BloodToken>) {
        val bloodFile = file as? BloodFile ?: return
        val model = BloodFileModel.get(bloodFile)
        for (token in tokens) {
            if (token.isComment) continue
            if (token.type === T.KEYWORD && token.text == "self") {
                throw BloodExtractionException(
                    "The selection uses `self`; extracting a free function cannot preserve the implicit receiver."
                )
            }
            if (token.type === T.KEYWORD && token.text == "Self") {
                throw BloodExtractionException(
                    "The selection uses the `Self` type; extracting a helper function cannot preserve the enclosing type context."
                )
            }
            if (token.text in setOf("return", "break", "continue", "recur", "defer", "errdefer", "fail") &&
                (token.type === T.KEYWORD || BloodRefactorText.isInsideContextualKeyword(token.leaf))
            ) {
                throw BloodExtractionException(
                    "The selection contains `${token.text}`, which cannot be moved into an extracted function without changing control flow."
                )
            }
        }
        // Assignments to local variables declared outside the selection would not be visible to the caller.
        for (i in tokens.indices) {
            val token = tokens[i]
            if (!BloodTokenRules.isAssignmentOperator(token.type)) continue
            val root = assignmentRoot(tokens, i) ?: continue
            if (!BloodRefactorText.isInsideReferenceExpr(root.leaf)) continue
            if (BloodRefactorText.isInsideDeclarationName(root.leaf, file)) continue
            val binding = model.resolveLocal(root.semanticText, root.startOffset) ?: continue
            val declRange = binding.element.textRange
            val declaredInside = declRange.startOffset >= start && declRange.endOffset <= end
            if (!declaredInside) {
                throw BloodExtractionException(
                    "The selection assigns to `${binding.name}`, which is declared outside the selection; " +
                        "an extracted function would update only its local parameter. Include the declaration or extract an expression instead."
                )
            }
        }
    }

    private fun assignmentRoot(tokens: List<BloodToken>, assignIndex: Int): BloodToken? {
        var j = assignIndex - 1
        if (j < 0) return null
        if (tokens[j].type !== T.IDENTIFIER) return null
        while (j >= 2 && tokens[j - 1].type === T.DOT && tokens[j - 2].type === T.IDENTIFIER) {
            j -= 2
        }
        return tokens[j].takeIf { it.type === T.IDENTIFIER }
    }
}

/**
 * Conservative type inference for extracted parameters and return types.
 *
 * Only explicit type annotations and unambiguous shapes are used: literal
 * strings, suffixed numeric literals, identifiers/fields/constants with an
 * explicit annotation, and calls to declarations with an explicit `-> Type`.
 * Anything else yields null (the generated function omits the annotation and
 * a warning is reported).
 */
internal object BloodTypeInference {

    private val INTEGER_SUFFIX = Regex("^[0-9][0-9_]*(?:0[xX][0-9a-fA-F_]+)?(?:u8|u16|u32|u64|usize|i8|i16|i32|i64|isize)$")
    private val INTEGER_SUFFIX_TAIL = Regex("(u8|u16|u32|u64|usize|i8|i16|i32|i64|isize)$")
    private val FLOAT_SUFFIX_TAIL = Regex("(f32|f64)$")

    fun inferTypeOfRange(file: PsiFile, start: Int, end: Int, tokens: List<BloodToken>): String? {
        if (tokens.isEmpty()) return null
        // A structured interpolated string (`STRING_START` ... `STRING_END`) is a `str`.
        if (isWholeStringLiteral(tokens)) return "str"
        // Strip balanced outer parentheses.
        if (tokens.size >= 2 && tokens.first().type === T.LPAREN && tokens.last().type === T.RPAREN) {
            if (enclosingParenIsWhole(tokens)) {
                val inner = tokens.subList(1, tokens.size - 1)
                if (inner.isNotEmpty()) {
                    return inferTypeOfRange(file, inner.first().startOffset, inner.last().endOffset, inner)
                }
            }
        }
        if (tokens.size == 1) {
            return inferSingleToken(file, tokens[0])
        }
        // Unary prefix on a typed operand (`-a`, `~a`).
        if (tokens.size >= 2 && (tokens.first().type === T.MINUS || tokens.first().type === T.TILDE ||
                tokens.first().type === T.PLUS)
        ) {
            val inner = tokens.subList(1, tokens.size)
            return inferTypeOfRange(file, inner.first().startOffset, inner.last().endOffset, inner)
        }
        // Arithmetic/bitwise binary expression: if both sides have the same known type,
        // the result has that type. Comparisons/logical operators are not guessed.
        val binary = findTopLevelBinaryOperator(tokens)
        if (binary != null && binary.second in ARITHMETIC_OPERATORS) {
            val leftTokens = tokens.subList(0, binary.first)
            val rightTokens = tokens.subList(binary.first + 1, tokens.size)
            if (leftTokens.isNotEmpty() && rightTokens.isNotEmpty()) {
                val left = inferTypeOfRange(file, leftTokens.first().startOffset, leftTokens.last().endOffset, leftTokens)
                val right = inferTypeOfRange(file, rightTokens.first().startOffset, rightTokens.last().endOffset, rightTokens)
                if (left != null && left == right) return left
            }
            return null
        }
        // A call expression: path `(` ... `)` with the closing paren at the very end.
        val firstParen = findTopLevelOpenParen(tokens) ?: return null
        if (firstParen > 0 && tokens.last().type === T.RPAREN && matchingParenIsLast(tokens, firstParen)) {
            val callee = tokens.subList(0, firstParen)
            if (!isPath(callee)) return null
            val target = resolveTargetAt(file, callee.first().startOffset)
            val decl = declarationOf(target) ?: return null
            return explicitReturnType(decl)
        }
        // A plain path (value of a constant/field/local): resolve its last segment;
        // for a multi-segment path, never fall back to the receiver's type.
        if (isPath(tokens)) {
            val target = if (tokens.size == 1) {
                resolveTargetAt(file, tokens.last().startOffset) ?: resolveTargetAt(file, tokens.first().startOffset)
            } else {
                resolveTargetAt(file, tokens.last().startOffset)
            }
            val decl = declarationOf(target) ?: return null
            return declaredTypeTextOf(target, decl)
        }
        return null
    }

    private val ARITHMETIC_OPERATORS = setOf(
        T.PLUS, T.MINUS, T.STAR, T.SLASH, T.PERCENT, T.AMP, T.PIPE, T.CARET, T.SHL, T.SHR,
    )

    /** Finds the first binary operator at delimiter depth 0 (skipping a leading unary sign). */
    private fun findTopLevelBinaryOperator(tokens: List<BloodToken>): Pair<Int, IElementType>? {
        var depth = 0
        for (i in tokens.indices) {
            val type = tokens[i].type
            when (type) {
                T.LPAREN, T.LBRACKET, T.LBRACE -> depth++
                T.RPAREN, T.RBRACKET, T.RBRACE -> if (depth > 0) depth--
                else -> {}
            }
            if (depth == 0 && i > 0 && type in ARITHMETIC_OPERATORS) {
                // `-` directly after another operator or at the start is unary; `i > 0`
                // already excludes the start, and a binary operator must follow a value.
                val prev = tokens[i - 1].type
                if (prev in ARITHMETIC_OPERATORS || prev === T.LPAREN || prev === T.DOT) continue
                return i to type
            }
        }
        return null
    }

    private fun isWholeStringLiteral(tokens: List<BloodToken>): Boolean {
        if (tokens.isEmpty() || tokens.first().type !== T.STRING_START || tokens.last().type !== T.STRING_END) {
            return false
        }
        var depth = 0
        for (i in tokens.indices) {
            when (tokens[i].type) {
                T.STRING_START -> depth++
                T.STRING_END -> {
                    depth--
                    if (depth < 0) return false
                    if (depth == 0 && i != tokens.lastIndex) return false
                }
                else -> {}
            }
        }
        return depth == 0
    }

    private fun enclosingParenIsWhole(tokens: List<BloodToken>): Boolean {
        var depth = 0
        for (i in tokens.indices) {
            when (tokens[i].type) {
                T.LPAREN -> depth++
                T.RPAREN -> {
                    depth--
                    if (depth == 0 && i != tokens.lastIndex) return false
                }
                else -> {}
            }
        }
        return depth == 0
    }

    private fun findTopLevelOpenParen(tokens: List<BloodToken>): Int? {
        var depth = 0
        for (i in tokens.indices) {
            when (tokens[i].type) {
                T.LPAREN -> {
                    if (depth == 0) return i
                    depth++
                }
                T.LBRACKET, T.LBRACE -> depth++
                T.RPAREN, T.RBRACKET, T.RBRACE -> if (depth > 0) depth--
                else -> {}
            }
        }
        return null
    }

    private fun matchingParenIsLast(tokens: List<BloodToken>, openIndex: Int): Boolean {
        var depth = 0
        for (i in openIndex until tokens.size) {
            when (tokens[i].type) {
                T.LPAREN -> depth++
                T.RPAREN -> {
                    depth--
                    if (depth == 0) return i == tokens.lastIndex
                }
                else -> {}
            }
        }
        return false
    }

    private fun isPath(tokens: List<BloodToken>): Boolean {
        if (tokens.isEmpty() || tokens.size % 2 == 0) return false
        for (i in tokens.indices) {
            if (i % 2 == 0) {
                if (tokens[i].type !== T.IDENTIFIER) return false
            } else {
                if (tokens[i].type !== T.DOT) return false
            }
        }
        return true
    }

    private fun inferSingleToken(file: PsiFile, token: BloodToken): String? {
        return when (token.type) {
            T.STRING, T.RAW_STRING, T.BLOCK_STRING -> "str"
            T.INTEGER -> if (INTEGER_SUFFIX.matches(token.text)) INTEGER_SUFFIX_TAIL.find(token.text)?.groupValues?.get(1) else null
            T.FLOAT -> FLOAT_SUFFIX_TAIL.find(token.text)?.groupValues?.get(1)
            T.IDENTIFIER -> {
                val semantic = token.semanticText
                val bloodFile = file as? BloodFile
                if (bloodFile != null) {
                    val binding = BloodFileModel.get(bloodFile).resolveLocal(semantic, token.startOffset)
                    if (binding != null) {
                        BloodSelectionAnalyzer.declaredTypeText(binding.element)?.let { return it }
                        inferSimpleLetLiteralType(binding.element)?.let { return it }
                    }
                }
                val target = resolveTargetAt(file, token.startOffset)
                val decl = declarationOf(target) ?: return null
                return declaredTypeTextOf(target, decl)
            }
            else -> null
        }
    }

    /**
     * One-level inference for an untyped `let name = literal` binding: string
     * and suffixed numeric literals have an unambiguous type; everything else
     * returns null rather than guessing.
     */
    private fun inferSimpleLetLiteralType(bindingElement: PsiElement): String? {
        val letDecl = bindingElement.parent ?: return null
        if (letDecl.node?.elementType !== T.LET_DECL) return null
        val eq = letDecl.node?.findChildByType(T.EQ) ?: return null
        val start = eq.startOffset + eq.textLength
        val end = letDecl.textRange.endOffset
        if (start >= end) return null
        val tokens = BloodRefactorText.tokensIn(letDecl, start, end)
        if (tokens.isEmpty()) return null
        if (isWholeStringLiteral(tokens)) return "str"
        if (tokens.size != 1) return null
        return when (tokens[0].type) {
            T.STRING, T.RAW_STRING, T.BLOCK_STRING -> "str"
            T.INTEGER -> if (INTEGER_SUFFIX.matches(tokens[0].text)) {
                INTEGER_SUFFIX_TAIL.find(tokens[0].text)?.groupValues?.get(1)
            } else null
            T.FLOAT -> FLOAT_SUFFIX_TAIL.find(tokens[0].text)?.groupValues?.get(1)
            else -> null
        }
    }

    private fun resolveTargetAt(file: PsiFile, offset: Int): PsiElement? {
        var ref = file.findReferenceAt(offset)
        var guard = 0
        while (ref != null && guard++ < 4) {
            val resolved = ref.resolve()
            if (resolved != null) return resolved
            // Try the first segment of the path if the offset was not on it.
            break
        }
        return null
    }

    private fun declarationOf(target: PsiElement?): PsiElement? {
        if (target == null) return null
        val recognized = setOf(
            T.FN_DECL, T.OP_DECL, T.CONST_DECL, T.FIELD_DECL, T.PARAM, T.VARIANT_DECL, T.BINDER,
            T.STRUCT_DECL, T.ENUM_DECL, T.TYPE_ALIAS_DECL,
        )
        var current: PsiElement? = target
        while (current != null && current !is PsiFile) {
            val type = current.node?.elementType
            if (type != null && type in recognized) return current
            if (type === T.NAME) {
                val parent = current.parent
                if (parent != null && parent.node?.elementType in recognized) return parent
            }
            current = current.parent
        }
        return null
    }

    private fun declaredTypeTextOf(target: PsiElement?, decl: PsiElement): String? {
        BloodSelectionAnalyzer.declaredTypeText(decl)?.let { return it }
        if (target != null && target !== decl) {
            BloodSelectionAnalyzer.declaredTypeText(target)?.let { return it }
        }
        return null
    }

    fun explicitReturnType(decl: PsiElement): String? {
        val source = decl.containingFile?.text ?: return null
        val arrow = decl.node?.findChildByType(T.ARROW) ?: return null
        val start = arrow.startOffset + arrow.textLength
        var end = decl.textRange.endOffset
        var child = arrow.treeNext
        var seenTypeToken = false
        val clauseTypes = setOf("needs", "fails", "where", "from")
        val clauseKeywords = setOf("requires", "ensures")
        while (child != null) {
            val type = child.elementType
            if (type === T.LBRACE || type === T.BLOCK || type === T.SEMICOLON) {
                end = child.startOffset
                break
            }
            if (type === T.WHITE_SPACE) {
                if (seenTypeToken && child.text.contains('\n')) {
                    end = child.startOffset
                    break
                }
                child = child.treeNext
                continue
            }
            if (type === T.CONTEXTUAL_KEYWORD && child.text in clauseTypes) {
                end = child.startOffset
                break
            }
            if (type === T.KEYWORD && child.text in clauseKeywords) {
                end = child.startOffset
                break
            }
            seenTypeToken = true
            child = child.treeNext
        }
        if (start >= end) return null
        val text = source.substring(start.coerceAtMost(source.length), end.coerceAtMost(source.length)).trim()
        // A return type is never empty and should not absorb a newline into a following clause/body.
        if (text.isEmpty()) return null
        return text
    }

    fun enclosingFunctionReturnType(file: PsiFile, bodyBlock: PsiElement): String? {
        var current: PsiElement? = bodyBlock
        while (current != null && current !is PsiFile) {
            val type = current.node?.elementType
            if (type === T.FN_DECL || type === T.OP_DECL) {
                // Only when the block is this declaration's own body block.
                var child = current.node?.firstChildNode
                while (child != null) {
                    if (child.elementType === T.BLOCK) {
                        return if (child.psi === bodyBlock) explicitReturnType(current) else null
                    }
                    child = child.treeNext
                }
                return null
            }
            current = current.parent
        }
        return null
    }
}
