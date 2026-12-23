package org.bloodlang.intellij.refactoring.delete

import com.intellij.openapi.application.ReadAction
import com.intellij.openapi.project.DumbService
import com.intellij.openapi.project.IndexNotReadyException
import com.intellij.openapi.project.Project
import com.intellij.openapi.util.TextRange
import com.intellij.psi.PsiDirectory
import com.intellij.psi.PsiElement
import com.intellij.psi.PsiFile
import com.intellij.psi.PsiManager
import com.intellij.psi.PsiNamedElement
import com.intellij.psi.PsiNameIdentifierOwner
import com.intellij.psi.search.FileTypeIndex
import com.intellij.psi.search.GlobalSearchScope
import com.intellij.psi.search.LocalSearchScope
import com.intellij.psi.search.SearchScope
import com.intellij.psi.search.searches.ReferencesSearch
import com.intellij.psi.tree.IElementType
import com.intellij.psi.util.PsiTreeUtil
import org.bloodlang.intellij.BloodFileType
import org.bloodlang.intellij.BloodTypes as T
import org.bloodlang.intellij.psi.BloodFile
import org.bloodlang.intellij.refactoring.extract.BloodRefactorText
import org.bloodlang.intellij.refactoring.extract.BloodTextEdit

/** A Blood declaration that can be offered for Safe Delete. */
class BloodDeleteTarget(
    /** The declaration node (or the other agent's named element wrapper) that owns the name. */
    val element: PsiElement,
    /** Structural declaration node whose text region is deleted. */
    val declarationNode: PsiElement,
    val name: String,
    val semanticName: String,
    val nameElement: PsiElement,
    val kind: IElementType?,
    val namedElement: PsiNamedElement?,
    val isCompanion: Boolean,
)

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
) {
    val isSafe: Boolean get() = supported && plan != null && usages.isEmpty() && conflicts.isEmpty()

    /** Human-readable warning message used by the UI and by tests. */
    fun describeProblems(): String {
        val lines = ArrayList<String>()
        lines.addAll(conflicts)
        if (usages.isNotEmpty()) {
            for (usage in usages) lines.add("• ${usage.describe()}")
        }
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
        return ReadAction.compute<BloodSafeDeleteAnalysis, RuntimeException> {
            val target = targetFor(element)
                ?: return@compute BloodSafeDeleteAnalysis(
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
        return ReadAction.compute<BloodSafeDeleteAnalysis, RuntimeException> {
            analyzeTargetInternal(target)
        }
    }

    fun canDelete(element: PsiElement): Boolean = analyze(element).isSafe

    fun delete(element: PsiElement): BloodSafeDeleteOutcome {
        val target = ReadAction.compute<BloodDeleteTarget?, RuntimeException> { targetFor(element) }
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
        val applied = BloodRefactorText.applyEdits(project, "Safe Delete", file, plan)
        return if (applied) {
            BloodSafeDeleteOutcome.Deleted(target.name, plan)
        } else {
            BloodSafeDeleteOutcome.Refused(
                BloodSafeDeleteAnalysis(
                    target = target,
                    supported = false,
                    plan = plan,
                    usages = analysis.usages,
                    conflicts = listOf("Could not edit ${file.name}: the document is not editable."),
                )
            )
        }
    }

    // ------------------------------------------------------------------
    // Analysis
    // ------------------------------------------------------------------

    private fun analyzeTargetInternal(target: BloodDeleteTarget): BloodSafeDeleteAnalysis {
        if (!isDeletableTarget(target)) {
            return BloodSafeDeleteAnalysis(
                target = target,
                supported = false,
                plan = null,
                usages = emptyList(),
                conflicts = listOf("Files, directories, packages and project roots cannot be deleted as a Blood declaration."),
            )
        }
        val planResult = BloodDeletePlanBuilder(project, target).build()
        val usages = LinkedHashMap<String, BloodSafeDeleteUsage>()

        if (target.namedElement != null) {
            val scope = searchScope(target, target.element.containingFile)
            val references = try {
                ReferencesSearch.search(target.namedElement, scope, false).findAll()
            } catch (e: IndexNotReadyException) {
                emptyList()
            } catch (e: RuntimeException) {
                emptyList()
            }
            for (reference in references) {
                val refElement = reference.element
                if (!refElement.isValid) continue
                if (PsiTreeUtil.isAncestor(target.element, refElement, false)) continue
                if (refElement.containingFile === target.element.containingFile &&
                    insideAnyEdit(refElement, planResult.edits)
                ) continue
                val file = refElement.containingFile ?: continue
                val base = refElement.textRange
                val refRange = reference.rangeInElement
                val absolute = if (refRange.length > 0) refRange.shiftRight(base.startOffset) else base
                val range = if (base.contains(absolute) && !absolute.isEmpty) absolute else base
                val key = "${file.virtualFile?.path ?: file.name}:${range.startOffset}:${range.endOffset}"
                if (usages.containsKey(key)) continue
                val text = file.text.substring(range.startOffset.coerceAtMost(file.textLength), range.endOffset.coerceAtMost(file.textLength))
                usages[key] = BloodSafeDeleteUsage(
                    file = file,
                    range = range,
                    element = refElement,
                    text = text,
                    line = BloodRefactorText.lineNumber(file.text, range.startOffset),
                    resolved = true,
                )
            }
        }

        // Member-like declarations may be referenced through unresolved value receivers.
        if (needsUnresolvedMemberScan(target)) {
            val resolvedTarget = target.namedElement
            val scanFiles = LinkedHashSet<BloodFile>()
            scanFiles.addAll(bloodFilesInProject())
            (target.element.containingFile as? BloodFile)?.let { scanFiles.add(it) }
            for (file in scanFiles) {
                for (leaf in identifierLeaves(file)) {
                    val semantic = T.semanticName(leaf.text)
                    if (semantic != target.semanticName) continue
                    if (PsiTreeUtil.isAncestor(target.element, leaf, false)) continue
                    if (leaf.containingFile === target.element.containingFile && insideAnyEdit(leaf, planResult.edits)) continue
                    if (BloodRefactorText.isInsideDeclarationName(leaf, file)) continue
                    val offset = leaf.textRange.startOffset
                    val keyPrefix = "${file.virtualFile?.path ?: file.name}:$offset"
                    if (usages.keys.any { it.startsWith("$keyPrefix:") }) continue
                    val resolved = resolveAtLeaf(file, leaf)
                    if (resolved != null) {
                        if (resolvedTarget != null && equivalent(resolved, resolvedTarget)) continue
                        // Resolves to a different declaration: not a usage of this target.
                        continue
                    }
                    if (!isPotentialMemberOccurrence(file, leaf, target)) continue
                    val line = BloodRefactorText.lineNumber(file.text, offset)
                    val lineStart = BloodRefactorText.lineStart(file.text, offset)
                    val lineEnd = BloodRefactorText.lineEnd(file.text, offset)
                    val snippet = file.text.substring(lineStart, lineEnd)
                    usages[keyPrefix] = BloodSafeDeleteUsage(
                        file = file,
                        range = leaf.textRange,
                        element = leaf,
                        text = snippet,
                        line = line,
                        resolved = false,
                    )
                }
            }
        }

        val conflicts = ArrayList<String>()
        if (!planResult.supported) {
            conflicts.add(planResult.message ?: "No safe syntactic deletion region could be determined.")
        }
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
        )
    }

    private fun isDeletableTarget(target: BloodDeleteTarget): Boolean {
        val element = target.element
        if (!element.isValid) return false
        if (element is PsiFile || element is PsiDirectory) return false
        val file = element.containingFile ?: return false
        if (!BloodRefactorText.isBloodFile(file)) return false
        if (element is PsiFile || element.node?.elementType === T.FILE) return false
        return target.semanticName.isNotEmpty()
    }

    private fun searchScope(target: BloodDeleteTarget, file: PsiFile?): SearchScope {
        val kind = target.kind
        val isLocal = kind === T.PARAM || kind === T.TYPE_PARAM || kind === T.BINDER
        return if (isLocal && file != null) LocalSearchScope(file) else GlobalSearchScope.projectScope(project)
    }

    private fun needsUnresolvedMemberScan(target: BloodDeleteTarget): Boolean {
        val kind = target.kind
        return kind === T.FIELD_DECL || kind === T.VARIANT_DECL || kind === T.OP_DECL || target.isCompanion
    }

    private fun bloodFilesInProject(): List<BloodFile> {
        val psiManager = PsiManager.getInstance(project)
        val virtualFiles = try {
            if (DumbService.getInstance(project).isDumb) emptyList() else {
                FileTypeIndex.getFiles(BloodFileType, GlobalSearchScope.projectScope(project)).toList()
            }
        } catch (e: IndexNotReadyException) {
            emptyList()
        }
        val result = ArrayList<BloodFile>()
        for (vf in virtualFiles) {
            val psi = psiManager.findFile(vf) as? BloodFile ?: continue
            result.add(psi)
        }
        return result
    }

    private fun identifierLeaves(file: PsiFile): List<PsiElement> {
        val result = ArrayList<PsiElement>()
        fun visit(element: PsiElement) {
            val child = element.firstChild
            if (child == null) {
                if (element.node?.elementType === T.IDENTIFIER) result.add(element)
                return
            }
            var current: PsiElement? = child
            while (current != null) {
                visit(current)
                current = current.nextSibling
            }
        }
        visit(file)
        return result
    }

    private fun resolveAtLeaf(file: PsiFile, leaf: PsiElement): PsiElement? {
        var current: PsiElement? = leaf
        while (current != null && current !is PsiFile) {
            if (current.node?.elementType === T.REFERENCE_EXPR) {
                val ref = current.reference
                if (ref != null) return try { ref.resolve() } catch (e: RuntimeException) { null }
                break
            }
            current = current.parent
        }
        val ref = file.findReferenceAt(leaf.textRange.startOffset)
        return try { ref?.resolve() } catch (e: RuntimeException) { null }
    }

    private fun equivalent(a: PsiElement, b: PsiElement): Boolean {
        if (a === b) return true
        return try {
            PsiManager.getInstance(project).areElementsEquivalent(a, b)
        } catch (e: RuntimeException) {
            a.textRange == b.textRange && a.containingFile === b.containingFile
        }
    }

    private fun isPotentialMemberOccurrence(file: PsiFile, leaf: PsiElement, target: BloodDeleteTarget): Boolean {
        val prev = BloodRefactorText.prevSignificantLeaf(leaf)
        val prevType = prev?.node?.elementType
        if (prevType === T.DOT) return true
        // Struct/enum field labels and shorthand fields (`Line { qty: 1 }`, `Line { qty }`).
        if (target.kind === T.FIELD_DECL) {
            val next = BloodRefactorText.nextSignificantLeaf(leaf)
            val nextType = next?.node?.elementType
            if (isInsideStructLiteral(leaf)) {
                if (nextType === T.COLON) return true
                if (nextType === T.COMMA || nextType === T.RBRACE) return true
            }
        }
        return false
    }

    private fun isInsideStructLiteral(leaf: PsiElement): Boolean {
        var current: PsiElement? = leaf.parent
        while (current != null && current !is PsiFile) {
            val type = current.node?.elementType
            if (type === T.STRUCT_LITERAL) return true
            if (type === T.BLOCK || type === T.FIELD_LIST || type === T.VARIANT_LIST) return false
            current = current.parent
        }
        return false
    }

    private fun insideAnyEdit(element: PsiElement, edits: List<BloodTextEdit>): Boolean {
        if (edits.isEmpty()) return false
        val range = element.textRange
        return edits.any { edit ->
            edit.range.endOffset > edit.range.startOffset &&
                edit.range.startOffset <= range.startOffset &&
                edit.range.endOffset >= range.startOffset
        }
    }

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

        private val LOCAL_BINDING_KINDS: Set<IElementType> = setOf(T.PARAM, T.TYPE_PARAM, T.BINDER)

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
                val resolved = try { enclosingReference.reference?.resolve() } catch (e: RuntimeException) { null }
                if (resolved != null) {
                    targetFor(resolved)?.let { return it }
                }
            }
            var current: PsiElement? = leaf
            while (current != null && current !is PsiFile) {
                val kind = current.node?.elementType
                if (kind != null && (kind in TARGET_KINDS || current is PsiNamedElement)) {
                    val target = targetFor(current)
                    if (target != null) {
                        val nameRange = target.nameElement.textRange
                        val inName = kind in LOCAL_BINDING_KINDS && nameRange.contains(leaf.textRange)
                        if (inName || nameRange.contains(leaf.textRange)) return target
                    }
                }
                current = current.parent
            }
            return null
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
         * Returns a deletable target for [element] (a declaration node, a named
         * element wrapper, or a reference that resolves to a declaration).
         */
        fun targetFor(element: PsiElement): BloodDeleteTarget? {
            if (!element.isValid) return null
            if (element is PsiFile || element is PsiDirectory) return null
            val file = element.containingFile ?: return null
            if (!BloodRefactorText.isBloodFile(file)) return null
            if (element.node?.elementType === T.FILE) return null

            // A reference expression resolves to its declaration.
            if (element.node?.elementType === T.REFERENCE_EXPR) {
                val resolved = try { element.reference?.resolve() } catch (e: RuntimeException) { null }
                if (resolved != null && resolved !== element) return targetFor(resolved)
                return null
            }

            // Find the structural declaration node. Generic named elements added by
            // another agent may be wrappers around (or nested in) the structural node.
            var node: PsiElement = element
            var structural: PsiElement? = null
            var current: PsiElement? = element
            while (current != null && current !is PsiFile) {
                val kind = current.node?.elementType
                if (kind != null && kind in TARGET_KINDS) {
                    structural = current
                    break
                }
                if (kind === T.LET_DECL || kind === T.BLOCK) {
                    // Never climb out of a block or a `let` pattern to an enclosing
                    // declaration: an unknown local named element must not resolve to
                    // the surrounding function.
                    break
                }
                current = current.parent
            }
            if (structural == null) {
                // Generic PsiNamedElement that is not wrapped in a known structural node.
                if (element is PsiNamedElement) {
                    val nameId = (element as? PsiNameIdentifierOwner)?.nameIdentifier
                    if (nameId == null) return null
                    val name = element.name ?: nameId.text
                    return BloodDeleteTarget(
                        element = element,
                        declarationNode = element,
                        name = name,
                        semanticName = T.semanticName(name),
                        nameElement = BloodRefactorText.firstCodeLeaf(nameId) ?: nameId,
                        kind = element.node?.elementType,
                        namedElement = element,
                        isCompanion = false,
                    )
                }
                return null
            }
            node = structural
            val kind = node.node?.elementType
            // Reject a structural node when the original element is a child that is not its name.
            val owner = node as? PsiNameIdentifierOwner
            val nameElement: PsiElement?
            val name: String?
            if (owner != null) {
                val id = owner.nameIdentifier
                nameElement = id?.let { BloodRefactorText.firstCodeLeaf(it) ?: it } ?: nameElementLeaf(node)
                name = owner.name ?: nameElement?.text
            } else {
                nameElement = nameElementLeaf(node)
                name = nameElement?.text
            }
            if (name == null || nameElement == null) return null
            // A generic named element nested in a let/field/param/... but not the declaration name
            // (for example a pattern binder read) is not a target.
            if (element !== node && element !== nameElement) {
                val wrapperName = (element as? PsiNamedElement)?.name
                val wrapperId = (element as? PsiNameIdentifierOwner)?.nameIdentifier
                if (wrapperName != null && wrapperId != null) {
                    // Use the wrapper as the named element but keep the structural node for deletion.
                    val wrapperIsSame = T.semanticName(wrapperName) == T.semanticName(name)
                    if (!wrapperIsSame) return null
                    val wrapperNamed = element as? PsiNamedElement
                    return BloodDeleteTarget(
                        element = element,
                        declarationNode = node,
                        name = wrapperName,
                        semanticName = T.semanticName(wrapperName),
                        nameElement = BloodRefactorText.firstCodeLeaf(wrapperId) ?: wrapperId,
                        kind = kind,
                        namedElement = wrapperNamed,
                        isCompanion = isCompanionNode(node),
                    )
                }
            }
            val named = (element as? PsiNamedElement) ?: (node as? PsiNamedElement)
            return BloodDeleteTarget(
                element = element,
                declarationNode = node,
                name = name,
                semanticName = T.semanticName(name),
                nameElement = nameElement,
                kind = kind,
                namedElement = named,
                isCompanion = isCompanionNode(node),
            )
        }

        private fun nameElementLeaf(node: PsiElement): PsiElement? {
            val nameNode = node.node?.findChildByType(T.NAME)
            if (nameNode != null) {
                return BloodRefactorText.firstCodeLeaf(nameNode.psi) ?: nameNode.psi
            }
            // Structural declarations such as op/param fall back to the first direct identifier.
            var child = node.node?.firstChildNode
            while (child != null) {
                if (child.elementType === T.IDENTIFIER) return child.psi
                if (child.firstChildNode == null && child.elementType !== T.WHITE_SPACE) {
                    // keep looking through modifiers (contextual keywords are composites)
                }
                child = child.treeNext
            }
            return null
        }

        private fun isCompanionNode(node: PsiElement): Boolean {
            val kind = node.node?.elementType ?: return false
            if (kind !in T.TOP_LEVEL_NAMED_TYPES) return false
            if (kind !== T.FN_DECL && kind !== T.STRUCT_DECL && kind !== T.ENUM_DECL &&
                kind !== T.CONST_DECL && kind !== T.TYPE_ALIAS_DECL && kind !== T.TRAIT_DECL &&
                kind !== T.SERVICE_DECL && kind !== T.LAYER_DECL && kind !== T.BUNDLE_DECL
            ) return false
            val nameNode = node.node?.findChildByType(T.NAME) ?: return false
            var child = node.node?.firstChildNode
            while (child != null && child !== nameNode) {
                if (child.elementType === T.REFERENCE_EXPR) return true
                child = child.treeNext
            }
            return false
        }
    }
}

/**
 * Computes the syntactic edit(s) that remove a declaration. The plan may use
 * more than one edit (for example removing a previous list comma plus the
 * declaration's own line).
 */
internal class BloodDeletePlanBuilder(
    private val project: Project,
    private val target: BloodDeleteTarget,
) {
    class Result(
        val supported: Boolean,
        val edits: List<BloodTextEdit>,
        val message: String?,
    )

    private val file: PsiFile? get() = target.declarationNode.containingFile

    fun build(): Result {
        val node = target.declarationNode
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
        var lastIncluded: PsiElement? = null
        var shrBoundaryEnd: Int? = null
        while (leaf != null && leaf.textRange.startOffset < parent.textRange.endOffset) {
            val type = leaf.node?.elementType
            when (type) {
                T.COMMA -> if (angleDepth == 0) break
                T.GT -> {
                    if (angleDepth == 0) break
                    angleDepth--
                }
                T.LT -> angleDepth++
                T.SHR -> {
                    when {
                        angleDepth >= 2 -> angleDepth -= 2 // closes two nested generic arguments
                        angleDepth == 1 -> {
                            // `>>` closes the bound's generic argument list and then the
                            // enclosing type-parameter list: include only the first `>`.
                            shrBoundaryEnd = leaf.textRange.startOffset + 1
                            break
                        }
                        else -> break // closes the enclosing type-parameter list
                    }
                }
                else -> {}
            }
            lastIncluded = leaf
            leaf = BloodRefactorText.nextSignificantLeaf(leaf)
        }
        if (shrBoundaryEnd != null) {
            end = shrBoundaryEnd
        } else if (lastIncluded != null) {
            end = lastIncluded.textRange.endOffset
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
            val comma = nextLeaf!!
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

    private fun firstLeafOf(offset: Int, node: PsiElement): PsiElement? {
        val file = node.containingFile ?: return null
        return file.findElementAt(offset)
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
