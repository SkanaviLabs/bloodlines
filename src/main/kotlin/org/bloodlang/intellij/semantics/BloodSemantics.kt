// Copyright 2026 Stanislav Yurin, AI Security Engineering LLC d/b/a Skanavi Labs
// SPDX-License-Identifier: Apache-2.0

package org.bloodlang.intellij.semantics

import com.intellij.psi.PsiElement
import org.bloodlang.intellij.psi.BloodFile
import org.bloodlang.intellij.psi.BloodReferenceExprImpl
import org.bloodlang.intellij.resolve.BloodProjectIndex
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ConcurrentLinkedQueue

/**
 * Public facade for Blood's native semantic model.
 *
 * Callers must already be inside a read action (as with name resolution).
 * All results are computed from the current PSI and the cached per-file /
 * project semantic models; no compiler or language server is invoked.
 */
object BloodSemantics {

    /**
     * Runs [action] with a session for [file]. Sessions are reused, one thread at a
     * time, for as long as the project snapshot and the file stay unchanged.
     */
    fun <R> withSession(file: BloodFile, action: (BloodSemanticSession) -> R): R {
        val snapshot = BloodProjectIndex.getInstance(file.project).snapshot()
            ?: return action(BloodSemanticSession(file, null))
        return snapshot.semanticsOf(file).withSession(action)
    }

    /**
     * The target of [element], resolved at most once per project snapshot. The
     * platform's `ResolveCache` is not used because it only follows PSI changes, while
     * targets also change when files join or leave the workspace inventory.
     */
    internal fun cachedTarget(
        file: BloodFile,
        element: PsiElement,
        resolve: (BloodSemanticSession) -> PsiElement?,
    ): PsiElement? {
        val snapshot = BloodProjectIndex.getInstance(file.project).snapshot()
            ?: return resolve(BloodSemanticSession(file, null))
        val semantics = snapshot.semanticsOf(file)
        semantics.targets[element]?.let { return it.element }
        val target = semantics.withSession(resolve)
        semantics.targets[element] = BloodFileSemantics.Target(target)
        return target
    }

    /**
     * Tolerant member name access for `FIELD_DECL`, `VARIANT_DECL` and
     * `OP_DECL` composites. Returns the member's named element if the parser
     * exposes it as [com.intellij.psi.PsiNamedElement], otherwise its
     * identifier leaf.
     */
    fun memberNameElement(composite: PsiElement, expectedName: String? = null): PsiElement? =
        BloodMemberNames.nameElement(composite, expectedName)

    /** The semantic name of a member composite, tolerant of plain leaves and named elements. */
    fun memberName(composite: PsiElement): String? = BloodMemberNames.nameOf(composite)

    /** Infers the value type of [reference] in its current expression context. */
    fun inferTypeAt(reference: BloodReferenceExprImpl): BloodType? {
        val file = reference.containingFile as? BloodFile ?: return null
        return withSession(file) { it.inference.inferReferenceType(reference) }
    }

    /**
     * Resolves a named field label (a plain label leaf in a struct literal or
     * struct/variant pattern) to its field declaration on the inferred owner
     * type. Returns `null` for unknown/ambiguous owners.
     */
    fun resolveFieldLabelTarget(labelElement: PsiElement): PsiElement? {
        val file = labelElement.containingFile as? BloodFile ?: return null
        return withSession(file) { it.inference.resolveFieldLabelTarget(labelElement) }
    }

    /**
     * Infers the type of a parameter or pattern/`let` binder from its explicit
     * annotation or initializer (`let p = Point { ... }`, `for x in xs`).
     */
    fun inferBindingType(element: PsiElement): BloodType? {
        val file = element.containingFile as? BloodFile ?: return null
        return withSession(file) { it.inference.inferBindingType(element) }
    }
}

/** Results derived from one state of [file] and one project snapshot. */
internal class BloodFileSemantics(private val file: BloodFile, private val snapshot: BloodProjectIndex.Snapshot) {
    class Target(val element: PsiElement?)

    private val fileStamp = file.modificationStamp
    private val idleSessions = ConcurrentLinkedQueue<BloodSemanticSession>()
    val targets = ConcurrentHashMap<PsiElement, Target>()

    /** False after an edit the project index does not track (a file outside the workspace). */
    val isCurrent: Boolean get() = file.modificationStamp == fileStamp

    fun <R> withSession(action: (BloodSemanticSession) -> R): R {
        val session = idleSessions.poll() ?: BloodSemanticSession(file, snapshot)
        val result = action(session)
        // A session interrupted by an exception is dropped.
        idleSessions.add(session)
        return result
    }
}
