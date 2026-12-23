package org.bloodlang.intellij.resolve

import com.intellij.psi.PsiComment
import com.intellij.psi.PsiElement
import com.intellij.psi.PsiFile
import com.intellij.psi.PsiWhiteSpace
import org.bloodlang.intellij.BloodTypes as T
import org.bloodlang.intellij.psi.BloodFile
import org.bloodlang.intellij.psi.BloodNamedElementImpl
import org.bloodlang.intellij.psi.BloodReferenceExprImpl
import org.bloodlang.intellij.semantics.BloodReceiver
import org.bloodlang.intellij.semantics.BloodSemanticSession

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
 * Subsequent segments of a dotted path are resolved through the native
 * semantic model: a type qualifier resolves enum variants, trait/service/
 * layer operations and companions (`fn Line.total`, `layer Greeter.Plain`),
 * while a value receiver resolves the fields, impl/service operations and
 * companion methods declared for its inferred type (`line.qty`, `line.price()`,
 * `make_point().x`, `self.field`). Member lookup is always anchored to the
 * receiver's resolved type; it never guesses an unrelated same-named member.
 */
object BloodResolver {

    fun resolve(reference: BloodReference): PsiElement? {
        val expr = reference.element
        val file = expr.containingFile as? BloodFile ?: return null
        val chain = collectChain(expr)
        val model = BloodFileModel.get(file)
        val snapshot = BloodProjectIndex.getInstance(file.project).snapshot()
        val session = BloodSemanticSession(file, model, snapshot)
        val targets = resolveChain(chain.segments, chain.hasLeadingDot, file, model, snapshot, session)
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

    private fun nextSignificant(element: PsiElement): PsiElement? {
        var sibling = element.nextSibling
        while (sibling != null) {
            if (!isTrivia(sibling)) return sibling
            sibling = sibling.nextSibling
        }
        return null
    }

    /** True when the token before [dot] can end an expression (postfix member access). */
    private fun isPostfixDot(dot: PsiElement): Boolean {
        val before = prevSignificant(dot) ?: return false
        val type = before.node.elementType
        return when (type) {
            T.REFERENCE_EXPR, T.RPAREN, T.RBRACKET -> true
            T.STRUCT_LITERAL, T.IF_EXPR, T.MATCH_EXPR, T.LOOP_EXPR, T.FOR_EXPR, T.WHILE_EXPR,
            T.BLOCK, T.CLOSURE -> true
            T.KEYWORD -> before.text in setOf("self", "Self", "true", "false")
            T.INTEGER, T.FLOAT, T.CHAR, T.STRING, T.RAW_STRING, T.BLOCK_STRING, T.BYTE_STRING,
            T.C_STRING -> true
            else -> false
        }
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
        session: BloodSemanticSession,
    ): List<PsiElement?> {
        val targets = arrayOfNulls<PsiElement>(segments.size)
        if (segments.isEmpty()) return targets.toList()

        if (hasLeadingDot) {
            // Two shapes share `hasLeadingDot`:
            //  * a postfix member on a non-reference receiver expression
            //    (`make().x`, `(p).x`, `self.x`, `p.scale(2).x`, `"s".len`);
            //  * a genuine leading-dot variant/pattern (`.Some(x)`, `.Open`,
            //    `.Rect { ... }`) resolved against its expected/scrutinee type.
            val first = segments[0]
            val dot = prevSignificant(first)
            if (dot != null && dot.node.elementType === T.DOT) {
                if (isPostfixDot(dot)) {
                    val receiver = session.inference.inferReceiverBeforeDot(dot)
                    if (receiver != null) {
                        resolveMemberSteps(receiver, 0, targets, segments, file, model, session)
                    }
                } else {
                    val variant = session.inference.resolveLeadingDotVariant(first)
                    if (variant != null) {
                        targets[0] = variant.target
                        val receiver = variant.receiver
                        if (segments.size > 1 && receiver != null) {
                            resolveMemberSteps(receiver, 1, targets, segments, file, model, session)
                        }
                    }
                }
            }
            return targets.toList()
        }

        val first = segments[0]
        val firstName = T.semanticName(first.text)
        val firstOffset = first.textRange.startOffset

        // 1. Lexical scope.
        val local = model.resolveLocal(firstName, firstOffset)
        if (local != null) {
            targets[0] = local.element
            val receiver = session.inference.receiverForLocal(local.element)
            resolveMemberSteps(receiver, 1, targets, segments, file, model, session)
            return targets.toList()
        }

        // 2. Same-namespace top-level declaration.
        val namespace = model.namespaceAt(firstOffset)
        val sameNamespace = topLevelByQualified(qualify(namespace, firstName), file, model, snapshot)
        val top = pickSameNamespace(sameNamespace, file)
        if (top != null) {
            targets[0] = top.element
            val receiver = session.inference.receiverForTopLevel(top)
            resolveMemberSteps(receiver, 1, targets, segments, file, model, session)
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
                val receiver = session.inference.receiverForTopLevel(decl)
                resolveMemberSteps(receiver, k + 1, targets, segments, file, model, session)
                return targets.toList()
            }
        }
        return targets.toList()
    }

    /**
     * Resolves segments starting at [nextIndex] against [initial], threading
     * the semantic receiver (value type, type qualifier, callable or variant
     * constructor) from one segment to the next. [targets] receives the PSI
     * target (field leaf / named element, variant, operation, companion...)
     * for each resolved segment.
     */
    private fun resolveMemberSteps(
        initial: BloodReceiver?,
        nextIndex: Int,
        targets: Array<PsiElement?>,
        segments: List<BloodReferenceExprImpl>,
        file: BloodFile,
        model: BloodFileModel,
        session: BloodSemanticSession,
    ) {
        var receiver: BloodReceiver? = initial
        for (i in nextIndex until segments.size) {
            val current = receiver ?: break
            val ref = segments[i]
            val memberName = T.semanticName(ref.text)
            val isCall = nextSignificant(ref)?.node?.elementType === T.LPAREN
            val resolution = session.members.resolveMember(current, memberName, file, model, isCall) ?: break
            targets[i] = resolution.target
            val next = resolution.receiver
            if (next == null) break
            receiver = next
        }
    }

    // ---------------------------------------------------------------------
    // Candidate lookup and disambiguation (preserved plugin rules)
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
}
