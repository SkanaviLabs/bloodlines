// Copyright 2026 Stanislav Yurin, AI Security Engineering LLC d/b/a Skanavi Labs
// SPDX-License-Identifier: Apache-2.0

package org.bloodlang.intellij.refactoring.delete

import com.intellij.openapi.application.ReadAction
import com.intellij.openapi.project.DumbService
import com.intellij.openapi.project.IndexNotReadyException
import com.intellij.openapi.project.Project
import com.intellij.openapi.util.TextRange
import com.intellij.psi.PsiDirectory
import com.intellij.psi.PsiElement
import com.intellij.psi.PsiFile
import com.intellij.psi.PsiNameIdentifierOwner
import com.intellij.psi.search.searches.ReferencesSearch
import com.intellij.psi.tree.IElementType
import com.intellij.psi.util.PsiTreeUtil
import org.bloodlang.intellij.BloodTypes as T
import org.bloodlang.intellij.psi.BloodFile
import org.bloodlang.intellij.psi.BloodNamedElementImpl
import org.bloodlang.intellij.refactoring.extract.BloodExpressions
import org.bloodlang.intellij.refactoring.extract.BloodRefactorText
import org.bloodlang.intellij.refactoring.extract.BloodTextEdit

/** A Blood declaration that can be offered for Safe Delete. */
class BloodDeleteTarget(
    val element: BloodNamedElementImpl,
    /** Spelling in the source, with `r#` for raw identifiers. */
    val name: String,
    val nameElement: PsiElement,
) {
    val semanticName: String get() = T.semanticName(name)
    val kind: IElementType get() = element.kind
    val isCompanion: Boolean get() = element.isCompanion
}

/** One usage (a resolved reference or a possible unresolved member/label occurrence). */
data class BloodSafeDeleteUsage(
    val file: PsiFile?,
    val range: TextRange,
    val element: PsiElement?,
    val text: String,
    val line: Int,
    /** True when the occurrence was found through normal reference resolution. */
    val resolved: Boolean,
) {
    fun describe(): String {
        val fileName = file?.name ?: "<unknown>"
        val snippet = text.replace(Regex("\\s+"), " ").trim().take(60)
        val kind = if (resolved) "referenced" else "possible unresolved reference"
        return "$fileName:$line: $kind `$snippet`"
    }
}

/** Result of analysing a Safe Delete target without modifying anything. */
class BloodSafeDeleteAnalysis(
    val target: BloodDeleteTarget?,
    val supported: Boolean,
    val plan: List<BloodTextEdit>?,
    val usages: List<BloodSafeDeleteUsage>,
    val conflicts: List<String>,
    /** Text of the declaring file that [plan] was computed for. */
    internal val source: String = "",
) {
    val isSafe: Boolean get() = supported && plan != null && usages.isEmpty() && conflicts.isEmpty()

    /** Human-readable warning message used by the UI and by tests. */
    fun describeProblems(): String {
        val lines = ArrayList<String>()
        lines.addAll(conflicts)
        // Each usage already has its own conflict line.
        if (lines.isEmpty()) for (usage in usages) lines.add("• ${usage.describe()}")
        if (lines.isEmpty() && !supported) lines.add("This element cannot be safely deleted by the Blood plugin.")
        return lines.joinToString("\n")
    }
}

sealed class BloodSafeDeleteOutcome {
    abstract val deleted: Boolean

    data class Deleted(
        val name: String,
        val edits: List<BloodTextEdit>,
    ) : BloodSafeDeleteOutcome() {
        override val deleted: Boolean get() = true
    }

    data class Refused(val analysis: BloodSafeDeleteAnalysis) : BloodSafeDeleteOutcome() {
        override val deleted: Boolean get() = false
    }
}

/**
 * Headless, test-friendly Safe Delete for Blood.
 *
 * The processor finds direct and cross-file usages through
 * [ReferencesSearch] (which uses Blood's native name resolution) and, for
 * member-like declarations (fields, enum variants, operations and companion
 * functions), also looks for unresolved member/label occurrences of the same
 * name. It refuses to delete when any usage is found or when no clean
 * syntactic region can be computed, and otherwise deletes the declaration
 * together with the appropriate syntactic region (whole `let` statement,
 * parameter with comma handling, struct field line, top-level declaration and
 * its attached attributes/doc comment, ...).
 *
 * Files, directories, packages and project roots are never deletion targets.
 */
class BloodSafeDeleteProcessor(private val project: Project) {

    // ------------------------------------------------------------------
    // Public API
    // ------------------------------------------------------------------

    fun analyze(element: PsiElement): BloodSafeDeleteAnalysis {
        return ReadAction.computeBlocking<BloodSafeDeleteAnalysis, RuntimeException> {
            val target = targetFor(element)
                ?: return@computeBlocking BloodSafeDeleteAnalysis(
                    target = null,
                    supported = false,
                    plan = null,
                    usages = emptyList(),
                    conflicts = listOf("The caret is not on a deletable Blood declaration."),
                )
            analyzeTargetInternal(target)
        }
    }

    fun analyzeTarget(target: BloodDeleteTarget): BloodSafeDeleteAnalysis {
        return ReadAction.computeBlocking<BloodSafeDeleteAnalysis, RuntimeException> {
            analyzeTargetInternal(target)
        }
    }

    fun canDelete(element: PsiElement): Boolean = analyze(element).isSafe

    fun delete(element: PsiElement): BloodSafeDeleteOutcome {
        val target = ReadAction.computeBlocking<BloodDeleteTarget?, RuntimeException> { targetFor(element) }
            ?: return BloodSafeDeleteOutcome.Refused(
                BloodSafeDeleteAnalysis(
                    target = null,
                    supported = false,
                    plan = null,
                    usages = emptyList(),
                    conflicts = listOf("The caret is not on a deletable Blood declaration."),
                )
            )
        return deleteTarget(target)
    }

    fun deleteTarget(target: BloodDeleteTarget): BloodSafeDeleteOutcome {
        target.element.containingFile?.let { BloodRefactorText.commit(it) }
        val analysis = analyzeTarget(target)
        if (!analysis.isSafe) return BloodSafeDeleteOutcome.Refused(analysis)
        val plan = analysis.plan ?: return BloodSafeDeleteOutcome.Refused(analysis)
        val file = target.element.containingFile
            ?: return BloodSafeDeleteOutcome.Refused(
                BloodSafeDeleteAnalysis(
                    target, false, null, analysis.usages,
                    listOf("The declaration is not in a Blood file."),
                )
            )
        val problem = BloodRefactorText.applyEdits(project, "Safe Delete", file, analysis.source, plan)
            ?: return BloodSafeDeleteOutcome.Deleted(target.name, plan)
        return BloodSafeDeleteOutcome.Refused(BloodSafeDeleteAnalysis(target, false, plan, analysis.usages, listOf(problem)))
    }

    // ------------------------------------------------------------------
    // Analysis
    // ------------------------------------------------------------------

    private fun analyzeTargetInternal(target: BloodDeleteTarget): BloodSafeDeleteAnalysis {
        if (!target.element.isValid) {
            return BloodSafeDeleteAnalysis(
                target = target,
                supported = false,
                plan = null,
                usages = emptyList(),
                conflicts = listOf("The declaration no longer exists; try again."),
            )
        }
        if (DumbService.isDumb(project)) return withoutIndex(target)
        return try {
            analyzeWithIndex(target)
        } catch (_: IndexNotReadyException) {
            withoutIndex(target)
        }
    }

    private fun withoutIndex(target: BloodDeleteTarget) = BloodSafeDeleteAnalysis(
        target = target,
        supported = false,
        plan = null,
        usages = emptyList(),
        conflicts = listOf("Usages of `${target.name}` cannot be searched while the project is being indexed; try again when indexing finishes."),
    )

    private fun analyzeWithIndex(target: BloodDeleteTarget): BloodSafeDeleteAnalysis {
        val planResult = BloodDeletePlanBuilder(target).build()
        val usages = LinkedHashMap<String, BloodSafeDeleteUsage>()

        for (reference in ReferencesSearch.search(target.element, target.element.useScope, false).findAll()) {
            val refElement = reference.element
            if (PsiTreeUtil.isAncestor(target.element, refElement, false)) continue
            val absolute = reference.rangeInElement.shiftRight(refElement.textRange.startOffset)
            if (refElement.containingFile === target.element.containingFile && insideAnyEdit(absolute, planResult.edits)) continue
            addUsage(usages, refElement, absolute)
        }

        for (element in BloodDeleteDependents.of(target)) addUsage(usages, element, nameRange(element))

        for (leaf in BloodDeleteDependents.possibleUsages(target)) {
            val file = leaf.containingFile
            val text = file.text
            val offset = leaf.textRange.startOffset
            if (file === target.element.containingFile && insideAnyEdit(leaf.textRange, planResult.edits)) continue
            usages["${file.virtualFile?.path ?: file.name}:$offset"] = BloodSafeDeleteUsage(
                file = file,
                range = leaf.textRange,
                element = leaf,
                text = text.substring(BloodRefactorText.lineStart(text, offset), BloodRefactorText.lineEnd(text, offset)),
                line = BloodRefactorText.lineNumber(text, offset),
                resolved = false,
            )
        }

        val conflicts = ArrayList<String>()
        if (!planResult.supported) {
            conflicts.add(planResult.message ?: "No safe syntactic deletion region could be determined.")
        }
        BloodDeleteDependents.conflict(target)?.let { conflicts.add(it) }
        val usageList = usages.values.sortedWith(compareBy({ it.file?.name ?: "" }, { it.range.startOffset }))
        for (usage in usageList) {
            if (usage.resolved) {
                conflicts.add(
                    "`${target.name}` is referenced at ${usage.file?.name ?: "<unknown>"}:${usage.line} " +
                        "(`${usage.text.replace(Regex("\\s+"), " ").trim().take(60)}`); it cannot be safely deleted."
                )
            } else {
                conflicts.add(
                    "Possible unresolved reference to `${target.semanticName}` at ${usage.file?.name ?: "<unknown>"}:${usage.line} " +
                        "(`${usage.text.replace(Regex("\\s+"), " ").trim().take(60)}`). " +
                        "Member accesses and field labels are not always resolved without full type inference, so deleting could leave broken code."
                )
            }
        }
        return BloodSafeDeleteAnalysis(
            target = target,
            supported = planResult.supported,
            plan = planResult.edits,
            usages = usageList,
            conflicts = conflicts,
            source = target.element.containingFile.text,
        )
    }

    private fun addUsage(usages: MutableMap<String, BloodSafeDeleteUsage>, element: PsiElement, range: TextRange) {
        val file = element.containingFile
        usages.putIfAbsent(
            "${file.virtualFile?.path ?: file.name}:${range.startOffset}:${range.endOffset}",
            BloodSafeDeleteUsage(
                file = file,
                range = range,
                element = element,
                text = range.substring(file.text),
                line = BloodRefactorText.lineNumber(file.text, range.startOffset),
                resolved = true,
            ),
        )
    }

    private fun nameRange(element: PsiElement): TextRange =
        (element as? PsiNameIdentifierOwner)?.nameIdentifier?.textRange ?: element.textRange

    private fun insideAnyEdit(range: TextRange, edits: List<BloodTextEdit>): Boolean = edits.any { it.range.contains(range) }

    // ------------------------------------------------------------------
    // Target resolution
    // ------------------------------------------------------------------

    companion object {
        private val TARGET_KINDS: Set<IElementType> = buildSet {
            addAll(T.TOP_LEVEL_NAMED_TYPES)
            add(T.FIELD_DECL)
            add(T.VARIANT_DECL)
            add(T.OP_DECL)
            add(T.PARAM)
            add(T.TYPE_PARAM)
            add(T.BINDER)
        }

        /**
         * Resolves the deletable declaration under [offset] in [file]. Caret on a
         * declaration name selects that declaration; caret on a reference selects
         * the resolved declaration. Returns null for files/roots and unrelated code.
         */
        fun targetAt(file: PsiFile, offset: Int): BloodDeleteTarget? {
            val text = file.text
            if (text.isEmpty()) return null
            val probe = offset.coerceIn(0, text.length - 1)
            val leaf = file.findElementAt(probe) ?: return null
            if (BloodRefactorText.isWhitespaceOrCommentLeaf(leaf)) return null
            // A caret on a usage resolves to the declaration it references.
            val enclosingReference = enclosingReferenceExpr(leaf)
            if (enclosingReference != null) {
                val resolved = enclosingReference.reference?.resolve()
                if (resolved != null) {
                    targetFor(resolved)?.let { return it }
                }
            }
            // Otherwise the caret has to be on the declared name itself.
            return targetFor(leaf)?.takeIf { it.nameElement === leaf }
        }

        private fun enclosingReferenceExpr(leaf: PsiElement): PsiElement? {
            var current: PsiElement? = leaf
            while (current != null && current !is PsiFile) {
                if (current.node?.elementType === T.REFERENCE_EXPR) return current
                if (current.firstChild != null) break
                current = current.parent
            }
            return null
        }

        /**
         * Returns a deletable target for [element]: a declaration, a part of its
         * header such as the name, or a reference that resolves to it.
         */
        fun targetFor(element: PsiElement): BloodDeleteTarget? {
            if (!element.isValid || element is PsiDirectory || !BloodRefactorText.isBloodFile(element.containingFile)) return null
            if (element.node?.elementType === T.REFERENCE_EXPR) {
                return element.reference?.resolve()?.takeIf { it !== element }?.let { targetFor(it) }
            }
            // A local in a block or `let` pattern never stands for the surrounding function.
            val declaration = generateSequence(element) { it.parent }
                .takeWhile { it !is PsiFile && it.node.elementType !== T.BLOCK && it.node.elementType !== T.LET_DECL }
                .firstOrNull { it.node.elementType in TARGET_KINDS } as? BloodNamedElementImpl ?: return null
            val nameElement = declaration.nameIdentifier ?: return null
            return BloodDeleteTarget(declaration, nameElement.text, nameElement)
        }
    }
}

/**
 * Computes the syntactic edit(s) that remove a declaration. The plan may use
 * more than one edit (for example removing a previous list comma plus the
 * declaration's own line).
 */
internal class BloodDeletePlanBuilder(
    private val target: BloodDeleteTarget,
) {
    class Result(
        val supported: Boolean,
        val edits: List<BloodTextEdit>,
        val message: String?,
    )

    private val file: PsiFile? get() = target.element.containingFile

    fun build(): Result {
        val node = target.element
        val file = file ?: return Result(false, emptyList(), "The declaration is not in a Blood file.")
        if (!BloodRefactorText.isBloodFile(file)) return Result(false, emptyList(), "The declaration is not in a Blood file.")
        val kind = node.node?.elementType
        val source = file.text
        return when {
            kind != null && kind in T.TOP_LEVEL_NAMED_TYPES -> {
                val start = includeLeadingAttributesAndDoc(file, node)
                Result(true, ownLineOrExactEdits(source, start, node.textRange.endOffset), null)
            }
            kind === T.FIELD_DECL -> structFieldPlan(file, node)
            kind === T.VARIANT_DECL -> variantPlan(file, node)
            kind === T.OP_DECL -> operationPlan(file, node)
            kind === T.PARAM -> parameterPlan(file, node)
            kind === T.TYPE_PARAM -> typeParameterPlan(file, node)
            kind === T.BINDER -> binderPlan(file, node)
            else -> genericPlan(file, node)
        }
    }

    // ------------------------------------------------------------------
    // Top-level / operations (whole-line deletion)
    // ------------------------------------------------------------------

    /**
     * Includes immediately preceding attribute lines (`@derive(...)`, `@inline`)
     * and attached doc comments (`/// ...`) in the deleted region. This walks
     * source lines so it works regardless of how the platform attaches skipped
     * comments and attributes to the AST.
     */
    private fun includeLeadingAttributesAndDoc(file: PsiFile, node: PsiElement): Int {
        val source = file.text
        var start = node.textRange.startOffset
        var currentLineStart = BloodRefactorText.lineStart(source, start)
        while (currentLineStart > 0) {
            val prevLineEnd = currentLineStart - 1
            if (prevLineEnd < 0 || source[prevLineEnd] != '\n') break
            val prevLineStart = BloodRefactorText.lineStart(source, prevLineEnd)
            val lineText = source.substring(prevLineStart, prevLineEnd).trim()
            if (lineText.startsWith("///") || (lineText.startsWith("@") && !lineText.startsWith("@#"))) {
                start = prevLineStart
                currentLineStart = prevLineStart
            } else {
                break
            }
        }
        return start
    }

    private fun ownLineOrExactEdits(source: String, start: Int, end: Int): List<BloodTextEdit> {
        val lineStart = BloodRefactorText.lineStart(source, start)
        val lineEnd = BloodRefactorText.lineEnd(source, end)
        val prefixBlank = BloodRefactorText.isBlank(source, lineStart, start)
        val suffix = source.substring(end.coerceAtMost(lineEnd), lineEnd)
        val suffixIsTrivia = suffix.trim().isEmpty() || suffix.trimStart().startsWith("//")
        if (prefixBlank && suffixIsTrivia) {
            var deleteEnd = if (lineEnd < source.length) lineEnd + 1 else lineEnd
            // If the deleted declaration was surrounded by blank lines, collapse one
            // so no double blank line is left behind.
            if (deleteEnd < source.length) {
                val prevLineEnd = lineStart - 1
                val previousLineIsBlank = prevLineEnd >= 0 && source[prevLineEnd] == '\n' &&
                    BloodRefactorText.isBlank(
                        source,
                        BloodRefactorText.lineStart(source, prevLineEnd),
                        prevLineEnd,
                    )
                val nextLineEnd = BloodRefactorText.lineEnd(source, deleteEnd)
                val nextLineIsBlank = BloodRefactorText.isBlank(source, deleteEnd, nextLineEnd)
                if (previousLineIsBlank && nextLineIsBlank) {
                    deleteEnd = if (nextLineEnd < source.length) nextLineEnd + 1 else nextLineEnd
                }
            }
            return listOf(BloodTextEdit(TextRange(lineStart, deleteEnd)))
        }
        return listOf(BloodTextEdit(TextRange(start, end)))
    }

    private fun operationPlan(file: PsiFile, node: PsiElement): Result {
        val source = file.text
        val start = includeLeadingAttributesAndDoc(file, node)
        return Result(true, ownLineOrExactEdits(source, start, node.textRange.endOffset), null)
    }

    // ------------------------------------------------------------------
    // List items: fields, variants, params, type params
    // ------------------------------------------------------------------

    private fun structFieldPlan(file: PsiFile, node: PsiElement): Result {
        val parent = node.parent
        if (parent == null || parent.node?.elementType !== T.FIELD_LIST) {
            return genericPlan(file, node)
        }
        val start = includeLeadingListAttributes(file, node, parent)
        return Result(true, listItemEdits(file, node, parent, start, node.textRange.endOffset, allowComma = true), null)
    }

    private fun variantPlan(file: PsiFile, node: PsiElement): Result {
        val parent = node.parent
        if (parent == null || parent.node?.elementType !== T.VARIANT_LIST) {
            return genericPlan(file, node)
        }
        val start = includeLeadingListAttributes(file, node, parent)
        return Result(true, listItemEdits(file, node, parent, start, node.textRange.endOffset, allowComma = true), null)
    }

    private fun includeLeadingListAttributes(file: PsiFile, node: PsiElement, parent: PsiElement): Int {
        var start = node.textRange.startOffset
        var sibling = node.node?.treePrev
        val parentStart = parent.textRange.startOffset
        while (sibling != null && sibling.startOffset > parentStart) {
            val type = sibling.elementType
            if (type === T.WHITE_SPACE) {
                if (sibling.text.count { it == '\n' } <= 1) {
                    sibling = sibling.treePrev
                    continue
                }
                break
            }
            if (type === T.ATTRIBUTE || type === T.DOC_COMMENT) {
                start = sibling.startOffset
                sibling = sibling.treePrev
                continue
            }
            break
        }
        return start
    }

    private fun parameterPlan(file: PsiFile, node: PsiElement): Result {
        val parent = node.parent
        if (parent == null || parent.node?.elementType !== T.PARAM_LIST) {
            return genericPlan(file, node)
        }
        val source = file.text
        val start = includeLeadingListAttributes(file, node, parent)
        var end = node.textRange.endOffset
        // A default value `= expr` is parsed outside the PARAM node; include it.
        val nextAfterNode = BloodRefactorText.nextSignificantLeaf(lastLeafOf(node) ?: node)
        if (nextAfterNode != null && nextAfterNode.textRange.startOffset <= parent.textRange.endOffset &&
            nextAfterNode.node?.elementType === T.EQ
        ) {
            val extended = scanUntilListDelimiter(parent, nextAfterNode.textRange.endOffset, parent.textRange.endOffset)
            end = extended
        }
        return Result(true, listItemEdits(file, node, parent, start, end, allowComma = true), null)
    }

    private fun typeParameterPlan(file: PsiFile, node: PsiElement): Result {
        val parent = node.parent
        if (parent == null || parent.node?.elementType !== T.TYPE_PARAM_LIST) {
            return genericPlan(file, node)
        }
        val start = node.textRange.startOffset
        var end = node.textRange.endOffset
        // Include bounds/defaults that follow the name inside the type parameter list.
        var angleDepth = 0
        var leaf: PsiElement? = BloodRefactorText.nextSignificantLeaf(lastLeafOf(node) ?: node)
        while (leaf != null && leaf.textRange.startOffset < parent.textRange.endOffset) {
            when (leaf.node?.elementType) {
                T.COMMA -> if (angleDepth == 0) break
                T.LT -> angleDepth++
                T.GT -> if (angleDepth == 0) break else angleDepth--
                else -> {}
            }
            end = leaf.textRange.endOffset
            leaf = BloodRefactorText.nextSignificantLeaf(leaf)
        }

        // If this is the only type parameter, remove the whole `<...>` list (empty `<>` is not valid Blood).
        val paramCount = countDirectTypeParams(parent)
        if (paramCount <= 1) {
            val fullStart = parent.textRange.startOffset
            val fullEnd = parent.textRange.endOffset
            return Result(true, listOf(BloodTextEdit(TextRange(fullStart, fullEnd))), null)
        }
        return Result(true, listItemEdits(file, node, parent, start, end, allowComma = true), null)
    }

    private fun countDirectTypeParams(parent: PsiElement): Int {
        var count = 0
        var child = parent.node?.firstChildNode
        while (child != null) {
            if (child.elementType === T.TYPE_PARAM) count++
            child = child.treeNext
        }
        return count
    }

    private fun scanUntilListDelimiter(root: PsiElement, from: Int, limit: Int): Int {
        // Token-based scan for a default-value region: strings and comments are single tokens,
        // so a `)` or `,` inside a string or comment is never mistaken for a delimiter.
        var parens = 0
        var brackets = 0
        var braces = 0
        var lastEnd = from
        for (token in BloodRefactorText.tokensIn(root, from, limit)) {
            if (token.isComment) continue
            val type = token.type
            if (parens == 0 && brackets == 0 && braces == 0 && (type === T.COMMA || type === T.RPAREN)) {
                break
            }
            when (type) {
                T.LPAREN -> parens++
                T.RPAREN -> if (parens > 0) parens--
                T.LBRACKET -> brackets++
                T.RBRACKET -> if (brackets > 0) brackets--
                T.LBRACE -> braces++
                T.RBRACE -> if (braces > 0) braces--
                else -> {}
            }
            lastEnd = token.endOffset
        }
        return lastEnd
    }

    /**
     * Removes a comma-separated or newline-separated list item, deleting its
     * own line when it owns one and handling adjacent commas otherwise.
     */
    private fun listItemEdits(
        file: PsiFile,
        node: PsiElement,
        parent: PsiElement,
        start: Int,
        end: Int,
        allowComma: Boolean,
    ): List<BloodTextEdit> {
        val source = file.text
        val parentRange = parent.textRange
        val lineStart = BloodRefactorText.lineStart(source, start)
        val lineEnd = BloodRefactorText.lineEnd(source, end)
        val prefixBlank = BloodRefactorText.isBlank(source, lineStart, start)

        val lastRegionLeaf = file.findElementAt((end - 1).coerceAtLeast(0)) ?: lastLeafOf(node) ?: node
        val nextLeaf = BloodRefactorText.nextSignificantLeaf(lastRegionLeaf)
        val nextComma = nextLeaf != null && nextLeaf.textRange.startOffset < parentRange.endOffset &&
            nextLeaf.node?.elementType === T.COMMA
        var commaOnLine: PsiElement? = null
        if (nextComma && allowComma) {
            val comma = nextLeaf
            if (comma.textRange.startOffset <= lineEnd) commaOnLine = comma
        }
        val suffixAfterEnd = source.substring(end.coerceAtMost(lineEnd), lineEnd)
        val suffixTrim = suffixAfterEnd.trim()
        val hasLeadingComma = suffixTrim.startsWith(",")
        val afterComma = if (hasLeadingComma) suffixTrim.substring(1).trimStart() else suffixTrim
        val suffixOk = afterComma.isEmpty() || afterComma.startsWith("//")

        if (prefixBlank && suffixOk) {
            // Own line(s): delete the whole line including its newline.
            val deleteEnd = if (lineEnd < source.length) lineEnd + 1 else lineEnd
            val edits = ArrayList<BloodTextEdit>()
            edits.add(BloodTextEdit(TextRange(lineStart, deleteEnd)))
            // If this was the last list item without a trailing comma, remove a comma that
            // belonged to the previous item so no dangling comma is left on its line.
            val hasTrailingComma = suffixTrim.startsWith(",")
            if (allowComma && !hasTrailingComma) {
                val firstRegionLeaf = file.findElementAt(start.coerceIn(0, (file.textLength - 1).coerceAtLeast(0))) ?: node
                val prevBeforeStart = BloodRefactorText.prevSignificantLeaf(firstRegionLeaf)
                if (prevBeforeStart != null && prevBeforeStart.textRange.startOffset >= parentRange.startOffset &&
                    prevBeforeStart.node?.elementType === T.COMMA
                ) {
                    edits.add(BloodTextEdit(prevBeforeStart.textRange))
                }
            }
            return edits
        }

        // Same-line list item.
        if (allowComma && commaOnLine != null) {
            var deleteEnd = commaOnLine.textRange.endOffset
            val text = file.text
            while (deleteEnd < text.length && (text[deleteEnd] == ' ' || text[deleteEnd] == '\t')) deleteEnd++
            return listOf(BloodTextEdit(TextRange(start, deleteEnd)))
        }
        val prevComma = findPrevCommaBefore(file, start, parent, node)
        if (allowComma && prevComma != null) {
            return listOf(BloodTextEdit(TextRange(prevComma.textRange.startOffset, end)))
        }
        return listOf(BloodTextEdit(TextRange(start, end)))
    }

    private fun findPrevCommaBefore(file: PsiFile, start: Int, parent: PsiElement, fallback: PsiElement): PsiElement? {
        val first = file.findElementAt(start.coerceIn(0, (file.textLength - 1).coerceAtLeast(0))) ?: fallback
        var leaf = BloodRefactorText.prevSignificantLeaf(first)
        return if (leaf != null && leaf.textRange.startOffset >= parent.textRange.startOffset &&
            leaf.node?.elementType === T.COMMA
        ) leaf else null
    }

    private fun lastLeafOf(node: PsiElement): PsiElement? {
        val end = node.textRange.endOffset
        val file = node.containingFile ?: return null
        return file.findElementAt((end - 1).coerceAtLeast(0))
    }

    // ------------------------------------------------------------------
    // Bindings
    // ------------------------------------------------------------------

    private fun binderPlan(file: PsiFile, node: PsiElement): Result {
        val parent = node.parent
        if (parent != null && parent.node?.elementType === T.LET_DECL && isSimpleLetBinder(parent, node)) {
            val expressions = BloodExpressions(file as BloodFile)
            val initializer = BloodExpressions.children(parent).lastOrNull { BloodExpressions.isExpression(it) }
            if (initializer != null && expressions.mayHaveSideEffects(initializer)) {
                return Result(
                    false,
                    emptyList(),
                    "`${target.name}` is unused, but its initializer `${initializer.text.take(60)}` may have side effects that " +
                        "deleting the statement would drop; replace the binding with `let _ = ..` if the value is not needed.",
                )
            }
            val source = file.text
            val letStart = parent.textRange.startOffset
            val letEnd = parent.textRange.endOffset
            val lineStart = BloodRefactorText.lineStart(source, letStart)
            val lineEnd = BloodRefactorText.lineEnd(source, letEnd)
            val prefixBlank = BloodRefactorText.isBlank(source, lineStart, letStart)
            val suffix = source.substring(letEnd.coerceAtMost(lineEnd), lineEnd)
            val suffixTrim = suffix.trim()
            val suffixAfterOptionalSemicolon = suffixTrim.removePrefix(";").trimStart()
            val suffixOk = suffixAfterOptionalSemicolon.isEmpty() || suffixAfterOptionalSemicolon.startsWith("//")
            if (prefixBlank && suffixOk) {
                val deleteEnd = if (lineEnd < source.length) lineEnd + 1 else lineEnd
                return Result(true, listOf(BloodTextEdit(TextRange(lineStart, deleteEnd))), null)
            }
            // Inline statement: include a following semicolon if present.
            var end = letEnd
            val next = BloodRefactorText.nextSignificantLeaf(lastLeafOf(parent) ?: parent)
            if (next != null && next.node?.elementType === T.SEMICOLON) {
                end = next.textRange.endOffset
            }
            return Result(true, listOf(BloodTextEdit(TextRange(letStart, end))), null)
        }
        return Result(
            false,
            emptyList(),
            "Binding `${target.name}` is part of a destructuring pattern, loop header, closure or match/if pattern; " +
                "it cannot be deleted without changing the surrounding construct.",
        )
    }

    private fun isSimpleLetBinder(letDecl: PsiElement, binder: PsiElement): Boolean {
        if (binder.parent !== letDecl) return false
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
        return count == 1
    }

    private fun genericPlan(file: PsiFile, node: PsiElement): Result {
        val source = file.text
        return Result(true, ownLineOrExactEdits(source, node.textRange.startOffset, node.textRange.endOffset), null)
    }
}
