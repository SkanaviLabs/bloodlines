// Copyright 2026 Stanislav Yurin, AI Security Engineering LLC d/b/a Skanavi
// SPDX-License-Identifier: Apache-2.0

package org.bloodlang.intellij.resolve

import com.intellij.openapi.util.TextRange
import com.intellij.psi.PsiElement
import com.intellij.psi.PsiFile
import com.intellij.psi.tree.IElementType
import com.intellij.psi.util.CachedValueProvider
import com.intellij.psi.util.CachedValuesManager
import org.bloodlang.intellij.BloodTypes as T
import org.bloodlang.intellij.psi.BloodFile
import org.bloodlang.intellij.psi.BloodNamedElementImpl
import org.bloodlang.intellij.psi.BloodVariantPayloadKind

/** A top-level Blood declaration as seen by name resolution. */
class BloodTopLevelDecl(
    val element: BloodNamedElementImpl,
    /** Semantic name (raw identifiers lose their `r#` prefix). */
    val name: String,
    /** Enclosing namespace, `""` for the root namespace. */
    val namespace: String,
    /** Owner segments for companion declarations (`["Line"]` in `fn Line.total`, `[]` otherwise). */
    val ownerSegments: List<String>,
    val kind: IElementType,
    val isPrivate: Boolean,
    val file: PsiFile,
    /** True when [ownerSegments] spell the full path (`fn shop.Line.total` declares `shop.Line.total` in any namespace). */
    val isAbsolutePath: Boolean = false,
) {
    /** The path this declaration's name is bound under: `shop` for `Line`, `shop.Line` for `fn Line.total`. */
    val bindingNamespace: String = buildString {
        if (!isAbsolutePath) append(namespace)
        for (owner in ownerSegments) {
            if (isNotEmpty()) append('.')
            append(owner)
        }
    }

    /** The one key a package may declare once, whatever the kind or visibility. */
    val qualifiedName: String = if (bindingNamespace.isEmpty()) name else "$bindingNamespace.$name"
    val isPublic: Boolean get() = !isPrivate
}

/**
 * A lexically scoped binding (parameter, type parameter or pattern binder) with one visibility interval.
 * A layer's state has one more for each operation declared before it.
 */
class BloodLocalBinding(
    val element: BloodNamedElementImpl,
    val name: String,
    val kind: IElementType,
    val visibleStart: Int,
    val visibleEnd: Int,
    /** Decides between intervals that start together: the greater one wins. */
    val declOffset: Int,
)

/**
 * A member declaration (struct field, enum variant or trait/service/layer/impl
 * operation) with its owner and declaration metadata for semantic inference.
 */
class BloodMemberDecl(
    val element: BloodNamedElementImpl,
    /** Semantic name (raw identifiers lose their `r#` prefix). */
    val name: String,
    val kind: IElementType,
    /** Semantic name of the direct owner (field -> struct/variant, variant -> enum, op -> type/impl). */
    val ownerName: String?,
    val ownerKind: IElementType?,
    /** Owner path + member name, e.g. `Line.qty`, `Status.Paid.at`, `Greeter.Plain.greet`. */
    val qualifiedName: String?,
    /** Declared field type or type alias target, trimmed; `null` when absent. */
    val typeText: String?,
    val typeRange: TextRange?,
    /** Operation/function return type, trimmed; `null` when absent. */
    val returnTypeText: String?,
    val returnTypeRange: TextRange?,
    /** Variant payload shape (UNIT for non-variants and unit variants). */
    val variantPayloadKind: BloodVariantPayloadKind,
    /** Struct-variant field declarations. */
    val variantFields: List<BloodNamedElementImpl>,
    /** Tuple-variant positional type texts. */
    val variantTupleTypeTexts: List<String>,
) {
    val isField: Boolean get() = kind === T.FIELD_DECL
    val isVariant: Boolean get() = kind === T.VARIANT_DECL
    val isOperation: Boolean get() = kind === T.OP_DECL
    val isPrivate: Boolean get() = element.isPrivateDeclaration
}

/**
 * Cached per-file view of Blood declarations and their lexical visibility.
 *
 * The model is rebuilt lazily whenever the PSI of this file changes. Depending
 * on the file itself (rather than the global PSI modification count) keeps the
 * cache effective: editing an unrelated file does not invalidate or rebuild it.
 * It is built from the current PSI and cached per file, which keeps declaration
 * lookup lightweight and responsive for interactive resolution (a handful of
 * declarations per file, cached between edits).
 */
class BloodFileModel private constructor(
    val file: BloodFile,
    val topLevel: List<BloodTopLevelDecl>,
    val topLevelByQualifiedName: Map<String, List<BloodTopLevelDecl>>,
    /** All fields, enum variants and operations declared in this file. */
    val members: List<BloodMemberDecl>,
    /** Members grouped by their direct owner element. */
    val membersByOwner: Map<BloodNamedElementImpl, List<BloodMemberDecl>>,
    /** Members grouped by semantic member name (e.g. all `qty` fields in the file). */
    val membersByName: Map<String, List<BloodMemberDecl>>,
    private val localByName: Map<String, List<BloodLocalBinding>>,
    private val namespaceStarts: List<NamespaceStart>,
) {
    private class NamespaceStart(val offset: Int, val name: String)

    /** Members directly owned by [owner] (e.g. fields of a struct or ops of a trait). */
    fun membersOwnedBy(owner: BloodNamedElementImpl): List<BloodMemberDecl> =
        membersByOwner[owner] ?: emptyList()

    /** Members declared with semantic name [name] in this file. */
    fun membersNamed(name: String): List<BloodMemberDecl> =
        membersByName[name] ?: emptyList()

    /** First member directly owned by [owner] with semantic name [name], if any. */
    fun member(owner: BloodNamedElementImpl, name: String): BloodNamedElementImpl? =
        membersOwnedBy(owner).firstOrNull { it.name == name }?.element

    /** The top-level declaration whose text contains [offset], if any. */
    fun topLevelAt(offset: Int): BloodTopLevelDecl? {
        var low = 0
        var high = topLevel.size - 1
        while (low <= high) {
            val middle = (low + high) ushr 1
            val range = topLevel[middle].element.textRange
            when {
                offset < range.startOffset -> high = middle - 1
                offset >= range.endOffset -> low = middle + 1
                else -> return topLevel[middle]
            }
        }
        return null
    }

    /** Namespace active at [offset]: the last `namespace` directive starting at or before it. */
    fun namespaceAt(offset: Int): String {
        var result = ""
        for (ns in namespaceStarts) {
            if (ns.offset <= offset) result = ns.name else break
        }
        return result
    }

    /**
     * Resolves [name] against all lexical bindings visible at [offset].
     *
     * A binding is visible when `visibleStart <= offset < visibleEnd`. Among the
     * visible candidates the one with the greatest `visibleStart` wins, which
     * implements nested block scoping and `let` shadowing; a `let` binder's
     * visibility starts after its initializer, so `let x = x + 1` resolves the
     * right-hand `x` to the previous binding.
     */
    fun resolveLocal(name: String, offset: Int): BloodLocalBinding? {
        val candidates = localByName[name] ?: return null
        var best: BloodLocalBinding? = null
        for (candidate in candidates) {
            if (offset >= candidate.visibleStart && offset < candidate.visibleEnd) {
                val current = best
                if (current == null ||
                    candidate.visibleStart > current.visibleStart ||
                    (candidate.visibleStart == current.visibleStart && candidate.declOffset > current.declOffset)
                ) {
                    best = candidate
                }
            }
        }
        return best
    }

    /** The visibility intervals of [element]; empty when it is never visible. */
    fun bindingsOf(element: BloodNamedElementImpl): List<BloodLocalBinding> =
        localByName[element.semanticName].orEmpty().filter { it.element === element }

    companion object {
        fun get(file: BloodFile): BloodFileModel {
            val manager = CachedValuesManager.getManager(file.project)
            return manager.getCachedValue(
                file,
                CachedValueProvider<BloodFileModel> {
                    // `PsiFile` is a supported CachedValue dependency whose timestamp is the
                    // file's own modification stamp, so edits to other files leave this model
                    // cached while edits to this file rebuild it.
                    CachedValueProvider.Result.create(build(file), file)
                },
            )
        }

        private val NAMESPACE_TOKEN = Regex("r#[A-Za-z_][A-Za-z0-9_]*|[A-Za-z_][A-Za-z0-9_]*")

        private fun build(file: BloodFile): BloodFileModel {
            // Pass 1: namespace directives in source order.
            val namespaceStarts = ArrayList<NamespaceStart>()
            var top = file.node.firstChildNode
            while (top != null) {
                if (top.elementType === T.NAMESPACE_DECL) {
                    val text = top.text
                    val afterKeyword = text.removePrefix("namespace")
                    val segments = NAMESPACE_TOKEN.findAll(afterKeyword)
                        .map { T.semanticName(it.value) }
                        .toList()
                    if (segments.isNotEmpty()) {
                        namespaceStarts.add(NamespaceStart(top.startOffset, segments.joinToString(".")))
                    }
                }
                top = top.treeNext
            }

            fun namespaceAt(offset: Int): String {
                var result = ""
                for (ns in namespaceStarts) {
                    if (ns.offset <= offset) result = ns.name else break
                }
                return result
            }

            // Pass 2: declarations, members and lexical bindings.
            val topLevelElements = ArrayList<BloodNamedElementImpl>()
            val memberElements = ArrayList<BloodNamedElementImpl>()
            val locals = HashMap<String, MutableList<BloodLocalBinding>>()

            fun visit(element: PsiElement) {
                if (element is BloodNamedElementImpl) {
                    val name = element.semanticName
                    if (name != null) {
                        if (element.isTopLevelKind) {
                            topLevelElements.add(element)
                        } else if (element.isMemberDeclaration) {
                            memberElements.add(element)
                        } else if (element.kind === T.PARAM || element.kind === T.TYPE_PARAM || element.kind === T.BINDER) {
                            fun add(range: Pair<Int, Int>, declOffset: Int) {
                                locals.getOrPut(name) { ArrayList() }.add(
                                    BloodLocalBinding(
                                        element = element,
                                        name = name,
                                        kind = element.kind,
                                        visibleStart = range.first,
                                        visibleEnd = range.second,
                                        declOffset = declOffset,
                                    )
                                )
                            }
                            visibleRange(element)?.let { add(it, element.textRange.startOffset) }
                            // The operation's own parameters start with it too, and win.
                            for (operation in operationsBeforeState(element)) {
                                add(operation.startOffset to operation.endOffset, operation.startOffset)
                            }
                        }
                    }
                }
                var child = element.firstChild
                while (child != null) {
                    visit(child)
                    child = child.nextSibling
                }
            }
            visit(file)
            val topLevel = topLevelDeclarations(file, topLevelElements, ::namespaceAt)

            val topByQualified = HashMap<String, MutableList<BloodTopLevelDecl>>()
            for (decl in topLevel) {
                topByQualified.getOrPut(decl.qualifiedName) { ArrayList() }.add(decl)
            }

            val members = ArrayList<BloodMemberDecl>(memberElements.size)
            val membersByOwner = HashMap<BloodNamedElementImpl, MutableList<BloodMemberDecl>>()
            val membersByName = HashMap<String, MutableList<BloodMemberDecl>>()
            for (element in memberElements) {
                val name = element.semanticName ?: continue
                val ownerElement = element.memberOwner as? BloodNamedElementImpl
                val decl = BloodMemberDecl(
                    element = element,
                    name = name,
                    kind = element.kind,
                    ownerName = element.memberOwnerName,
                    ownerKind = element.memberOwnerKind,
                    qualifiedName = qualifiedMemberName(element, name) { offset -> namespaceAt(offset) },
                    typeText = element.typeText,
                    typeRange = element.typeRange,
                    returnTypeText = element.returnTypeText,
                    returnTypeRange = element.returnTypeRange,
                    variantPayloadKind = element.variantPayloadKind,
                    variantFields = element.variantFields,
                    variantTupleTypeTexts = element.variantTupleTypeTexts,
                )
                members.add(decl)
                if (ownerElement != null) {
                    membersByOwner.getOrPut(ownerElement) { ArrayList() }.add(decl)
                }
                membersByName.getOrPut(name) { ArrayList() }.add(decl)
            }

            return BloodFileModel(
                file,
                topLevel,
                topByQualified,
                members,
                membersByOwner,
                membersByName,
                locals,
                namespaceStarts,
            )
        }

        /**
         * An uppercase owner (`fn Line.total`) binds in the lexical namespace. A lowercase owner
         * (`fn std.u8.min`) is an absolute path, unless it names a type of the same file and namespace.
         */
        private fun topLevelDeclarations(
            file: BloodFile,
            elements: List<BloodNamedElementImpl>,
            namespaceAt: (Int) -> String,
        ): List<BloodTopLevelDecl> {
            fun path(namespace: String, segments: List<String>) = namespace to segments.joinToString(".")
            val localTypes = elements.filter { it.kind in T.TYPE_LIKE_KINDS }.mapTo(HashSet()) {
                path(namespaceAt(it.textRange.startOffset), it.ownerSegments + it.semanticName.orEmpty())
            }
            return elements.mapNotNull { element ->
                val name = element.semanticName ?: return@mapNotNull null
                val namespace = namespaceAt(element.textRange.startOffset)
                val owners = element.ownerSegments
                BloodTopLevelDecl(
                    element = element,
                    name = name,
                    namespace = namespace,
                    ownerSegments = owners,
                    kind = element.kind,
                    isPrivate = element.isPrivateDeclaration,
                    file = file,
                    isAbsolutePath = owners.isNotEmpty() &&
                        !owners[0].first().isUpperCase() &&
                        path(namespace, owners) !in localTypes,
                )
            }
        }

        private fun qualifiedMemberName(
            element: BloodNamedElementImpl,
            name: String,
            namespaceAt: (Int) -> String,
        ): String? {
            val path = element.memberOwnerPath
            if (path.isEmpty()) return name
            var topElement: PsiElement? = element.parent
            var topNamed: BloodNamedElementImpl? = null
            while (topElement != null && topElement !is PsiFile) {
                if (topElement is BloodNamedElementImpl && topElement.isTopLevelKind) {
                    topNamed = topElement
                    break
                }
                topElement = topElement.parent
            }
            val ns = if (topNamed != null) namespaceAt(topNamed.textRange.startOffset) else ""
            return buildString {
                if (ns.isNotEmpty()) {
                    append(ns)
                    append('.')
                }
                for (segment in path) {
                    append(segment)
                    append('.')
                }
                append(name)
            }
        }

        private fun visibleRange(named: BloodNamedElementImpl): Pair<Int, Int>? {
            return when (named.kind) {
                T.PARAM, T.TYPE_PARAM -> {
                    val owner = nearestDeclOwner(named) ?: return null
                    val range = owner.textRange
                    range.startOffset to range.endOffset
                }
                T.BINDER -> binderRange(named)
                else -> null
            }
        }

        private fun nearestDeclOwner(element: PsiElement): PsiElement? {
            var parent = element.parent
            while (parent != null && parent !is PsiFile) {
                if (parent.node.elementType in T.DECL_OWNER_TYPES) return parent
                parent = parent.parent
            }
            return null
        }

        /**
         * Computes the visibility interval of a pattern binder from the construct
         * that owns it:
         *
         *  * binders in destructuring parameter patterns: the whole owning
         *    declaration (same visibility as named parameters), or the closure
         *    range for closure parameters.
         *  * `let` pattern binders: from the end of the `let` statement (after its
         *    initializer and optional `else` block) to the end of the enclosing
         *    block, closure or arm.
         *  * a layer's state: from the end of its `let` to the end of the layer; for
         *    earlier operations see [operationsBeforeState].
         *  * `for` and `loop` state binders: the loop body block.
         *  * match / catch arm binders: from the binder to the end of the arm
         *    (covering the guard and the arm body).
         *  * closure parameters: from the binder to the end of the closure.
         *  * `if` / `while ... is` pattern binders: from the binder to the end of
         *    the then/branch body block.
         *  * binders inside a [T.PATTERN] wrapper (an `is` pattern in an arbitrary
         *    expression with no condition body) have no visible scope.
         */
        private fun binderRange(binder: BloodNamedElementImpl): Pair<Int, Int>? {
            val start = binder.textRange.startOffset
            var parent: PsiElement? = binder.parent
            while (parent != null && parent !is PsiFile) {
                when (parent.node.elementType) {
                    T.PATTERN -> return null
                    T.PARAM, T.PARAM_LIST -> {
                        // Destructuring parameter wrapper: keep walking to the
                        // owning declaration or closure.
                    }
                    T.LET_DECL -> {
                        val assign = parent.node.findChildByType(T.EQ)
                        if (assign != null && start > assign.startOffset) {
                            // Defensive: a binder from an initializer expression is local to
                            // the `let` statement, never visible in the following statements.
                            val end = parent.textRange.endOffset
                            return if (start < end) start to end else null
                        }
                        val scope = layerOfState(parent) ?: nearestEnclosingScope(parent) ?: return null
                        val from = parent.textRange.endOffset
                        val end = scope.textRange.endOffset
                        return if (from < end) from to end else null
                    }
                    T.FOR_EXPR, T.LOOP_EXPR -> {
                        val block = firstDirectChildBlock(parent)
                        if (block != null) {
                            return block.textRange.startOffset to block.textRange.endOffset
                        }
                        if (parent.node.elementType === T.FOR_EXPR) {
                            // Comprehension (`[e * 2 for e in v]`) has no body block:
                            // the binder is visible in the enclosing bracket expression.
                            comprehensionBinderRange(parent)?.let { return it }
                        }
                        return null
                    }
                    T.IF_EXPR, T.WHILE_EXPR -> {
                        val block = firstDirectChildBlock(parent) ?: return null
                        return start to block.textRange.endOffset
                    }
                    T.MATCH_ARM, T.CATCH_ARM, T.CLOSURE -> {
                        return start to parent.textRange.endOffset
                    }
                    T.BLOCK -> {
                        return start to parent.textRange.endOffset
                    }
                    in T.DECL_OWNER_TYPES -> {
                        return parent.textRange.startOffset to parent.textRange.endOffset
                    }
                }
                parent = parent.parent
            }
            return null
        }

        /**
         * Visibility interval of a `for` binder inside a bracket comprehension
         * with no block body: from the opening `[` to the closing `]` that
         * enclose the `FOR_EXPR`.
         */
        private fun comprehensionBinderRange(forExpr: PsiElement): Pair<Int, Int>? {
            var open: com.intellij.lang.ASTNode? = null
            var depth = 0
            var prev = forExpr.node.treePrev
            while (prev != null) {
                when (prev.elementType) {
                    T.RBRACKET -> depth++
                    T.LBRACKET -> {
                        if (depth == 0) {
                            open = prev
                            break
                        }
                        depth--
                    }
                }
                prev = prev.treePrev
            }
            val opening = open ?: return null
            var close: com.intellij.lang.ASTNode? = null
            depth = 0
            var next = forExpr.node.treeNext
            while (next != null) {
                when (next.elementType) {
                    T.LBRACKET -> depth++
                    T.RBRACKET -> {
                        if (depth == 0) {
                            close = next
                            break
                        }
                        depth--
                    }
                }
                next = next.treeNext
            }
            val closing = close ?: return null
            val from = opening.startOffset + opening.textLength
            val end = closing.startOffset
            return if (from < end) from to end else null
        }

        /** The layer whose state [let] declares, or null for a statement. */
        private fun layerOfState(let: PsiElement): PsiElement? =
            let.parent?.takeIf { it.node.elementType === T.LAYER_DECL }

        /**
         * The operations declared before the layer state [binder]. A layer runs its `let` and `defer`
         * steps in order, but its operations see all of its state.
         */
        private fun operationsBeforeState(binder: BloodNamedElementImpl): List<TextRange> {
            val let = binder.parent?.takeIf { it.node.elementType === T.LET_DECL } ?: return emptyList()
            val layer = layerOfState(let) ?: return emptyList()
            return generateSequence(layer.firstChild) { it.nextSibling }.takeWhile { it !== let }
                .filter { it.node.elementType === T.OP_DECL }.map { it.textRange }.toList()
        }

        private fun nearestEnclosingScope(element: PsiElement): PsiElement? {
            var parent = element.parent
            while (parent != null && parent !is PsiFile) {
                when (parent.node.elementType) {
                    T.BLOCK, T.CLOSURE, T.MATCH_ARM, T.CATCH_ARM -> return parent
                }
                parent = parent.parent
            }
            return null
        }

        private fun firstDirectChildBlock(element: PsiElement): PsiElement? {
            var child = element.node.firstChildNode
            while (child != null) {
                if (child.elementType === T.BLOCK) return child.psi
                child = child.treeNext
            }
            return null
        }
    }
}
