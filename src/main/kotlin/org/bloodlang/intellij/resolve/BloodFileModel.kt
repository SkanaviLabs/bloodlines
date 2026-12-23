package org.bloodlang.intellij.resolve

import com.intellij.psi.PsiElement
import com.intellij.psi.PsiFile
import com.intellij.psi.tree.IElementType
import com.intellij.psi.util.CachedValueProvider
import com.intellij.psi.util.CachedValuesManager
import org.bloodlang.intellij.BloodTypes as T
import org.bloodlang.intellij.psi.BloodFile
import org.bloodlang.intellij.psi.BloodNamedElementImpl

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
) {
    /** Semantic name for a free declaration (`total`), `owner.name` for companions (`Line.total`). */
    val qualifiedName: String
        get() = buildString {
            if (namespace.isNotEmpty()) {
                append(namespace)
                append('.')
            }
            for (owner in ownerSegments) {
                append(owner)
                append('.')
            }
            append(name)
        }
    val isPublic: Boolean get() = !isPrivate
}

/** A lexically scoped binding (parameter, type parameter or pattern binder) with its visibility interval. */
class BloodLocalBinding(
    val element: BloodNamedElementImpl,
    val name: String,
    val kind: IElementType,
    val visibleStart: Int,
    val visibleEnd: Int,
    val declOffset: Int,
)

/**
 * Cached per-file view of Blood declarations and their lexical visibility.
 *
 * The model is rebuilt lazily whenever the PSI of this file changes. Depending
 * on the file itself (rather than the global PSI modification count) keeps the
 * cache effective: editing an unrelated file does not invalidate or rebuild it.
 * It is a plain PSI walk, not a stub index, which keeps the plugin simple and
 * correct for a pre-alpha language while still being cheap enough for
 * interactive resolution (a handful of declarations per file, cached between
 * edits).
 */
class BloodFileModel private constructor(
    val file: BloodFile,
    val topLevel: List<BloodTopLevelDecl>,
    val topLevelByQualifiedName: Map<String, List<BloodTopLevelDecl>>,
    private val localByName: Map<String, List<BloodLocalBinding>>,
    private val namespaceStarts: List<NamespaceStart>,
) {
    private class NamespaceStart(val offset: Int, val name: String)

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

            // Pass 2: declarations and lexical bindings.
            val topLevel = ArrayList<BloodTopLevelDecl>()
            val locals = HashMap<String, MutableList<BloodLocalBinding>>()

            fun visit(element: PsiElement) {
                if (element is BloodNamedElementImpl) {
                    val name = element.semanticName
                    if (name != null) {
                        if (element.isTopLevelKind) {
                            topLevel.add(
                                BloodTopLevelDecl(
                                    element = element,
                                    name = name,
                                    namespace = namespaceAt(element.textRange.startOffset),
                                    ownerSegments = ownerSegments(element),
                                    kind = element.kind,
                                    isPrivate = hasDirectContextual(element, "priv"),
                                    file = file,
                                )
                            )
                        } else if (element.kind === T.PARAM || element.kind === T.TYPE_PARAM || element.kind === T.BINDER) {
                            val range = visibleRange(element)
                            if (range != null) {
                                locals.getOrPut(name) { ArrayList() }.add(
                                    BloodLocalBinding(
                                        element = element,
                                        name = name,
                                        kind = element.kind,
                                        visibleStart = range.first,
                                        visibleEnd = range.second,
                                        declOffset = element.textRange.startOffset,
                                    )
                                )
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

            val topByQualified = HashMap<String, MutableList<BloodTopLevelDecl>>()
            for (decl in topLevel) {
                topByQualified.getOrPut(decl.qualifiedName) { ArrayList() }.add(decl)
            }

            return BloodFileModel(file, topLevel, topByQualified, locals, namespaceStarts)
        }

        /** Direct `REFERENCE_EXPR` children before the declared name (owner path of companions). */
        private fun ownerSegments(named: BloodNamedElementImpl): List<String> {
            val nameNode = named.node.findChildByType(T.NAME) ?: return emptyList()
            val result = ArrayList<String>()
            var child = named.node.firstChildNode
            while (child != null && child !== nameNode) {
                if (child.elementType === T.REFERENCE_EXPR) {
                    result.add(T.semanticName(child.text))
                }
                child = child.treeNext
            }
            return result
        }

        private fun hasDirectContextual(named: BloodNamedElementImpl, word: String): Boolean {
            var child = named.node.firstChildNode
            while (child != null) {
                if (child.elementType === T.CONTEXTUAL_KEYWORD && child.text == word) return true
                child = child.treeNext
            }
            return false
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
         *  * `let` pattern binders: from the end of the `let` statement (after its
         *    initializer and optional `else` block) to the end of the enclosing block.
         *  * `for` and `loop` state binders: the loop body block.
         *  * match / catch arm binders: from the binder to the end of the arm
         *    (covering the guard and the arm body).
         *  * closure parameters: from the binder to the end of the closure.
         *  * `if` / `while ... is` pattern binders: from the binder to the end of
         *    the then/branch body block.
         *  * binders inside a [T.PATTERN] wrapper (an `is` pattern in an arbitrary
         *    expression) and comprehension binders have no visible scope.
         */
        private fun binderRange(binder: BloodNamedElementImpl): Pair<Int, Int>? {
            val start = binder.textRange.startOffset
            var parent: PsiElement? = binder.parent
            while (parent != null && parent !is PsiFile) {
                when (parent.node.elementType) {
                    T.PATTERN -> return null
                    T.LET_DECL -> {
                        val assign = parent.node.findChildByType(T.EQ)
                        if (assign != null && start > assign.startOffset) {
                            // Defensive: a binder from an initializer expression is local to
                            // the `let` statement, never visible in the following statements.
                            val end = parent.textRange.endOffset
                            return if (start < end) start to end else null
                        }
                        val block = nearestAncestorBlock(parent) ?: return null
                        val from = parent.textRange.endOffset
                        val end = block.textRange.endOffset
                        return if (from < end) from to end else null
                    }
                    T.FOR_EXPR, T.LOOP_EXPR -> {
                        val block = firstDirectChildBlock(parent) ?: return null
                        return block.textRange.startOffset to block.textRange.endOffset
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
                }
                parent = parent.parent
            }
            return null
        }

        private fun nearestAncestorBlock(element: PsiElement): PsiElement? {
            var parent = element.parent
            while (parent != null && parent !is PsiFile) {
                if (parent.node.elementType === T.BLOCK) return parent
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

/** Returns the cached [BloodFileModel] for a Blood file. */
val BloodFile.model: BloodFileModel get() = BloodFileModel.get(this)

/** Namespace of a top-level declaration, derived from its file model. */
internal fun namespaceOf(element: PsiElement): String {
    val file = element.containingFile as? BloodFile ?: return ""
    return BloodFileModel.get(file).namespaceAt(element.textRange.startOffset)
}
