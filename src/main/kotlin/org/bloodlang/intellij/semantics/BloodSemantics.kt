package org.bloodlang.intellij.semantics

import com.intellij.psi.PsiElement
import org.bloodlang.intellij.psi.BloodFile
import org.bloodlang.intellij.psi.BloodReferenceExprImpl
import org.bloodlang.intellij.resolve.BloodFileModel
import org.bloodlang.intellij.resolve.BloodProjectIndex

/**
 * Public facade for Blood's native semantic model.
 *
 * Callers must already be inside a read action (as with name resolution).
 * All results are computed from the current PSI and the cached per-file /
 * project semantic models; no compiler or language server is invoked.
 */
object BloodSemantics {

    fun session(file: BloodFile): BloodSemanticSession {
        val model = BloodFileModel.get(file)
        val snapshot = BloodProjectIndex.getInstance(file.project).snapshot()
        return BloodSemanticSession(file, model, snapshot)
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
        return session(file).inference.inferReferenceType(reference)
    }

    /**
     * Resolves the semantic receiver (a value type, type qualifier, callable or
     * variant constructor) for [reference] in its expression context.
     */
    fun receiverAt(reference: BloodReferenceExprImpl): BloodReceiver? {
        val file = reference.containingFile as? BloodFile ?: return null
        return session(file).inference.inferReferenceReceiver(reference)
    }

    /** Infers the type of the expression that ends immediately before [element]. */
    fun inferTypeBefore(element: PsiElement): BloodType? {
        val file = element.containingFile as? BloodFile ?: return null
        return session(file).inference.inferReceiverBeforeDot(element)?.asValueType()
    }

    /**
     * Resolves a named field label (a plain label leaf in a struct literal or
     * struct/variant pattern) to its field declaration on the inferred owner
     * type. Returns `null` for unknown/ambiguous owners.
     */
    fun resolveFieldLabelTarget(labelElement: PsiElement): PsiElement? {
        val file = labelElement.containingFile as? BloodFile ?: return null
        return session(file).inference.resolveFieldLabelTarget(labelElement)
    }

    /**
     * Infers the type of a parameter or pattern/`let` binder from its explicit
     * annotation or initializer (`let p = Point { ... }`, `for x in xs`).
     */
    fun inferBindingType(element: PsiElement): BloodType? {
        val file = element.containingFile as? BloodFile ?: return null
        return session(file).inference.inferBindingType(element)
    }
}
