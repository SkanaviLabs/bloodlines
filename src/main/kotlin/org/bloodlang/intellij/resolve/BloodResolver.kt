package org.bloodlang.intellij.resolve

import com.intellij.psi.PsiComment
import com.intellij.psi.PsiElement
import com.intellij.psi.PsiFile
import com.intellij.psi.PsiWhiteSpace
import com.intellij.psi.tree.IElementType
import org.bloodlang.intellij.BloodTypes as T
import org.bloodlang.intellij.psi.BloodFile
import org.bloodlang.intellij.psi.BloodNamedElementImpl
import org.bloodlang.intellij.psi.BloodReferenceExprImpl

/**
 * Native name resolution for Blood.
 *
 * Resolution order for an identifier (or the first segment of a dotted path):
 *
 *  1. lexical bindings visible at the reference offset (parameters, type
 *     parameters, `let`/`for`/`loop`/arm/closure/`is` binders),
 *  2. top-level declarations in the same namespace (same file first, then
 *     unambiguous public declarations from other files, then a unique
 *     same-namespace private declaration),
 *  3. for dotted paths, the longest prefix that names a top-level declaration
 *     in a namespace (`shop.cart.Line` -> namespace `shop.cart`, name `Line`).
 *
 * Subsequent segments of a dotted path are only resolved when the preceding
 * segment resolved to a *type-like* declaration: enum variants, trait/service/
 * layer operations declared inside the type, and top-level companions such as
 * `fn Line.total` or `layer Greeter.Plain` declared for that type. Member
 * names after a local value, a function call, `self` or any other expression
 * with unknown type are left unresolved on purpose: the plugin has no type
 * inference, and a conservative miss is better than a wrong target.
 */
object BloodResolver {

    fun resolve(reference: BloodReference): PsiElement? {
        val expr = reference.element
        val file = expr.containingFile as? BloodFile ?: return null
        val chain = collectChain(expr)
        val model = BloodFileModel.get(file)
        val snapshot = BloodProjectIndex.getInstance(file.project).snapshot()
        val targets = resolveChain(chain.segments, chain.hasLeadingDot, file, model, snapshot)
        val index = chain.segments.indexOfFirst { it === expr }
        return if (index >= 0) targets.getOrNull(index) else null
    }

    // ---------------------------------------------------------------------
    // Dotted path reconstruction
    // ---------------------------------------------------------------------

    private class Chain(val segments: List<BloodReferenceExprImpl>, val hasLeadingDot: Boolean)

    private fun collectChain(expr: BloodReferenceExprImpl): Chain {
        val segments = ArrayList<BloodReferenceExprImpl>()
        segments.add(expr)
        var current: PsiElement = expr
        while (true) {
            val dot = prevSignificant(current) ?: break
            if (dot.node.elementType !== T.DOT) break
            val before = prevSignificant(dot) ?: break
            if (before !is BloodReferenceExprImpl) break
            segments.add(0, before)
            current = before
        }
        val first = segments[0]
        val beforeFirst = prevSignificant(first)
        val leadingDot = beforeFirst != null && beforeFirst.node.elementType === T.DOT
        return Chain(segments, leadingDot)
    }

    private fun prevSignificant(element: PsiElement): PsiElement? {
        var sibling = element.prevSibling
        while (sibling != null) {
            if (!isTrivia(sibling)) return sibling
            sibling = sibling.prevSibling
        }
        return null
    }

    private fun isTrivia(element: PsiElement): Boolean {
        if (element is PsiWhiteSpace || element is PsiComment) return true
        val type = element.node?.elementType
        return type === T.WHITE_SPACE || type === T.LINE_COMMENT || type === T.DOC_COMMENT || type === T.SHEBANG
    }

    // ---------------------------------------------------------------------
    // Core resolution
    // ---------------------------------------------------------------------

    private fun resolveChain(
        segments: List<BloodReferenceExprImpl>,
        hasLeadingDot: Boolean,
        file: BloodFile,
        model: BloodFileModel,
        snapshot: BloodProjectIndex.Snapshot?,
    ): List<PsiElement?> {
        val targets = arrayOfNulls<PsiElement>(segments.size)
        if (segments.isEmpty() || hasLeadingDot) return targets.toList()

        val first = segments[0]
        val firstName = T.semanticName(first.text)
        val firstOffset = first.textRange.startOffset

        // 1. Lexical scope.
        val local = model.resolveLocal(firstName, firstOffset)
        if (local != null) {
            targets[0] = local.element
            resolveMemberSteps(targets, 0, segments, file, model, snapshot)
            return targets.toList()
        }

        // 2. Same-namespace top-level declaration.
        val namespace = model.namespaceAt(firstOffset)
        val sameNamespace = topLevelByQualified(qualify(namespace, firstName), file, model, snapshot)
        val top = pickSameNamespace(sameNamespace, file)
        if (top != null) {
            targets[0] = top.element
            resolveMemberSteps(targets, 0, segments, file, model, snapshot)
            return targets.toList()
        }

        // 3. Qualified path: segments[0..k] spell `namespace.Name`.
        // Companions are keyed by their owner path (`shop.Line.total`) so the
        // unqualified map does not collide with free declarations, but dotted
        // resolution still reaches them through the type prefix: resolve
        // `shop.Line` to the struct first and then take the member/companion
        // step (`total`), which also resolves the intermediate type segment.
        if (segments.size >= 2) {
            for (k in segments.size - 1 downTo 1) {
                val qualified = (0..k).joinToString(".") { T.semanticName(segments[it].text) }
                val candidates = topLevelByQualified(qualified, file, model, snapshot)
                    .filter { it.ownerSegments.isEmpty() }
                val decl = pickQualified(candidates, file) ?: continue
                targets[k] = decl.element
                resolveMemberSteps(targets, k, segments, file, model, snapshot)
                return targets.toList()
            }
        }
        return targets.toList()
    }

    private fun resolveMemberSteps(
        targets: Array<PsiElement?>,
        startIndex: Int,
        segments: List<BloodReferenceExprImpl>,
        file: BloodFile,
        model: BloodFileModel,
        snapshot: BloodProjectIndex.Snapshot?,
    ) {
        for (i in startIndex + 1 until segments.size) {
            val current = targets[i - 1] ?: break
            targets[i] = resolveMember(current, T.semanticName(segments[i].text), file, model, snapshot)
        }
    }

    private fun resolveMember(
        target: PsiElement,
        memberName: String,
        refFile: BloodFile,
        refModel: BloodFileModel,
        snapshot: BloodProjectIndex.Snapshot?,
    ): PsiElement? {
        val named = target as? BloodNamedElementImpl ?: return null
        if (named.kind !in T.TYPE_LIKE_KINDS) return null

        // Direct members: enum variants, trait/service/layer operations.
        directMember(named, memberName)?.let { return it }

        // Companions and layers declared for the type: `fn Type.name`, `layer Service.Name`.
        val targetName = named.semanticName ?: return null
        val targetNamespace = namespaceOf(named)
        val candidates = ArrayList<BloodTopLevelDecl>()
        snapshot?.byName?.get(memberName)?.let { candidates.addAll(it) }
        refModel.topLevel.filter { it.name == memberName }.forEach { decl ->
            if (candidates.none { it.element === decl.element }) candidates.add(decl)
        }
        val targetFile = named.containingFile as? BloodFile
        if (targetFile != null) {
            BloodFileModel.get(targetFile).topLevel.filter { it.name == memberName }.forEach { decl ->
                if (candidates.none { it.element === decl.element }) candidates.add(decl)
            }
        }
        val companions = candidates.filter { decl ->
            decl.namespace == targetNamespace && ownerMatches(decl.ownerSegments, targetName, targetNamespace)
        }
        return pickCompanion(companions, refFile)
    }

    private fun directMember(named: BloodNamedElementImpl, memberName: String): PsiElement? {
        return when (named.kind) {
            T.ENUM_DECL -> {
                // Variants live inside the VARIANT_LIST child of the enum.
                var child = named.node.firstChildNode
                while (child != null) {
                    if (child.elementType === T.VARIANT_LIST || child.elementType === T.VARIANT_DECL) {
                        findMemberInContainer(child.psi, T.VARIANT_DECL, memberName)?.let { return it }
                    }
                    child = child.treeNext
                }
                null
            }
            T.TRAIT_DECL, T.SERVICE_DECL, T.LAYER_DECL -> findMemberInContainer(named, T.OP_DECL, memberName)
            else -> null
        }
    }

    private fun findMemberInContainer(container: PsiElement, childType: IElementType, memberName: String): PsiElement? {
        var child = container.node.firstChildNode
        while (child != null) {
            if (child.elementType === childType) {
                val leaf = firstPlainIdentifierLeaf(child.psi)
                if (leaf != null && T.semanticName(leaf.text) == memberName) return leaf
            }
            child = child.treeNext
        }
        return null
    }

    private fun firstPlainIdentifierLeaf(composite: PsiElement): PsiElement? {
        var child = composite.node.firstChildNode
        while (child != null) {
            if (child.elementType === T.IDENTIFIER) return child.psi
            // The name is always a direct leaf; stop at the first composite to avoid
            // descending into parameters or bodies.
            if (child.firstChildNode != null) return null
            child = child.treeNext
        }
        return null
    }

    private fun ownerMatches(ownerSegments: List<String>, typeName: String, typeNamespace: String): Boolean {
        if (ownerSegments.isEmpty()) return false
        if (ownerSegments.size == 1) return ownerSegments[0] == typeName
        if (ownerSegments.last() != typeName) return false
        val prefix = ownerSegments.dropLast(1).joinToString(".")
        return prefix == typeNamespace
    }

    // ---------------------------------------------------------------------
    // Candidate lookup and disambiguation
    // ---------------------------------------------------------------------

    private fun qualify(namespace: String, name: String): String =
        if (namespace.isEmpty()) name else "$namespace.$name"

    private fun topLevelByQualified(
        qualified: String,
        file: BloodFile,
        model: BloodFileModel,
        snapshot: BloodProjectIndex.Snapshot?,
    ): List<BloodTopLevelDecl> {
        val result = ArrayList<BloodTopLevelDecl>()
        snapshot?.byQualifiedName?.get(qualified)?.let { result.addAll(it) }
        model.topLevelByQualifiedName[qualified]?.forEach { decl ->
            if (result.none { it.element === decl.element }) result.add(decl)
        }
        return result
    }

    /**
     * Unqualified name in the same namespace: prefer the current file, then a
     * unique public declaration, then a single declaration (private included,
     * which mirrors sibling-file access to `priv` items in the same namespace).
     */
    private fun pickSameNamespace(candidates: List<BloodTopLevelDecl>, file: PsiFile): BloodTopLevelDecl? {
        if (candidates.isEmpty()) return null
        val sameFile = candidates.filter { it.file === file }
        if (sameFile.size == 1) return sameFile[0]
        if (sameFile.size > 1) return null
        val public = candidates.filter { it.isPublic }
        if (public.size == 1) return public[0]
        if (public.size > 1) return null
        return if (candidates.size == 1) candidates[0] else null
    }

    /**
     * Qualified spelling: a public declaration wins; without one, only the
     * file that declares the private item may use the qualified name.
     */
    private fun pickQualified(candidates: List<BloodTopLevelDecl>, file: PsiFile): BloodTopLevelDecl? {
        if (candidates.isEmpty()) return null
        val public = candidates.filter { it.isPublic }
        if (public.size == 1) return public[0]
        if (public.size > 1) {
            val sameFile = public.filter { it.file === file }
            return if (sameFile.size == 1) sameFile[0] else null
        }
        val sameFile = candidates.filter { it.file === file }
        return if (sameFile.size == 1) sameFile[0] else null
    }

    /**
     * Companion / layer candidate for member lookup. A private companion is only
     * visible from its own file; public companions are visible everywhere.
     */
    private fun pickCompanion(candidates: List<BloodTopLevelDecl>, refFile: PsiFile): PsiElement? {
        if (candidates.isEmpty()) return null
        val sameRefFile = candidates.filter { it.file === refFile }
        if (sameRefFile.size == 1) return sameRefFile[0].element
        if (sameRefFile.size > 1) {
            val public = sameRefFile.filter { it.isPublic }
            if (public.size == 1) return public[0].element
            return null
        }
        val visible = candidates.filter { it.isPublic || it.file === refFile }
        val public = visible.filter { it.isPublic }
        if (public.size == 1) return public[0].element
        if (public.size > 1) return null
        return if (visible.size == 1) visible[0].element else null
    }
}
