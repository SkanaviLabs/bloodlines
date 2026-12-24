// Copyright 2026 Stanislav Yurin, AI Security Engineering LLC d/b/a Skanavi Labs
// SPDX-License-Identifier: Apache-2.0

package org.bloodlang.intellij.resolve

import com.intellij.psi.PsiElement
import org.bloodlang.intellij.BloodTypes as T
import org.bloodlang.intellij.psi.BloodFile
import org.bloodlang.intellij.psi.BloodReferenceExprImpl
import org.bloodlang.intellij.semantics.BloodLookup
import org.bloodlang.intellij.semantics.BloodPsiNav
import org.bloodlang.intellij.semantics.BloodReceiver
import org.bloodlang.intellij.semantics.BloodSemanticSession
import org.bloodlang.intellij.semantics.BloodSemantics

/**
 * Native name resolution for Blood.
 *
 * Resolution order for an identifier (or the first segment of a dotted path):
 *
 *  1. lexical bindings visible at the reference offset (parameters, type
 *     parameters, `let`/`for`/`loop`/arm/closure/`is` binders),
 *  2. for a bare name in a pattern, a variant of the matched type,
 *  3. top-level declarations, by the rules of [BloodLookup]: the longest prefix
 *     of the path that names one, relative to the namespace in effect or absolute.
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
        return BloodSemantics.cachedTarget(file, expr) { resolve(expr, it) }
    }

    private fun resolve(expr: BloodReferenceExprImpl, session: BloodSemanticSession): PsiElement? {
        val chain = collectChain(expr)
        val targets = resolveChain(chain.segments, chain.hasLeadingDot, session.file, session.model, session.snapshot, session)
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
            val dot = BloodPsiNav.prevSignificant(current) ?: break
            if (dot.node.elementType !== T.DOT) break
            val before = BloodPsiNav.prevSignificant(dot) ?: break
            if (before !is BloodReferenceExprImpl) break
            segments.add(0, before)
            current = before
        }
        val first = segments[0]
        val beforeFirst = BloodPsiNav.prevSignificant(first)
        val leadingDot = beforeFirst != null && beforeFirst.node.elementType === T.DOT
        return Chain(segments, leadingDot)
    }

    /** True when the token before [dot] can end an expression (postfix member access). */
    private fun isPostfixDot(dot: PsiElement): Boolean {
        val before = BloodPsiNav.prevSignificant(dot) ?: return false
        val type = before.node.elementType
        return when (type) {
            T.REFERENCE_EXPR, T.RPAREN, T.RBRACKET -> true
            T.STRUCT_LITERAL, T.IF_EXPR, T.MATCH_EXPR, T.LOOP_EXPR, T.FOR_EXPR, T.WHILE_EXPR,
            T.BLOCK, T.CLOSURE -> true
            T.KEYWORD -> before.text in setOf("self", "Self", "true", "false")
            T.INTEGER, T.FLOAT, T.CHAR, T.RAW_STRING, T.BYTE_STRING,
            T.C_STRING -> true
            else -> false
        }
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
            val dot = BloodPsiNav.prevSignificant(first)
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

        // 2. A bare pattern name is a variant of the matched type if it has one.
        if (segments.size == 1) {
            session.inference.resolveBarePatternVariant(first)?.let {
                targets[0] = it.target
                return targets.toList()
            }
        }

        // 3. The longest prefix that names a declaration.
        val names = segments.map { T.semanticName(it.text) }
        val head = BloodLookup.resolveHead(names, firstOffset, file, model, snapshot)
        if (head != null) {
            targets[head.consumed - 1] = head.decl.element
            val receiver = session.inference.receiverForTopLevel(head.decl)
            resolveMemberSteps(receiver, head.consumed, targets, segments, file, model, session)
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
            // In `l.price.clone()` only `clone` is called, though the chain up to `price` ends there.
            val isCall = BloodPsiNav.nextSignificant(ref)?.node?.elementType !== T.DOT &&
                ref.parent?.let { session.inference.isCalleeInCall(it) } == true
            val resolution = session.members.resolveMember(current, memberName, file, model, isCall) ?: break
            targets[i] = resolution.target
            val next = resolution.receiver
            if (next == null) break
            receiver = next
        }
    }
}
