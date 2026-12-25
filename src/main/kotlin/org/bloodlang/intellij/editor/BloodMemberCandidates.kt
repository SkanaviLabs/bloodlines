// Copyright 2026 Stanislav Yurin, AI Security Engineering LLC d/b/a Skanavi
// SPDX-License-Identifier: Apache-2.0

package org.bloodlang.intellij.editor

import com.intellij.psi.PsiElement
import com.intellij.psi.PsiFile
import org.bloodlang.intellij.BloodTypes as T
import org.bloodlang.intellij.psi.BloodNamedElementImpl
import org.bloodlang.intellij.resolve.BloodTopLevelDecl
import org.bloodlang.intellij.semantics.BloodMemberKind
import org.bloodlang.intellij.semantics.BloodPsiNav
import org.bloodlang.intellij.semantics.BloodReceiver
import org.bloodlang.intellij.semantics.BloodSemanticSession
import org.bloodlang.intellij.semantics.BloodType
import org.bloodlang.intellij.semantics.implRecordsFor

/**
 * Enumerates what can follow the `.` of a receiver.
 *
 * The semantic model resolves one name at a time, so built-in members are found
 * by asking it about [BloodVocabulary.BUILTIN_MEMBERS]; completion can therefore
 * never offer a built-in member that would not resolve afterwards.
 */
internal class BloodMemberCandidates(
    private val session: BloodSemanticSession,
    private val originalFile: PsiFile,
) {
    /** [element] is `null` for a built-in member, which has no declaration in the project. */
    class Member(
        val name: String,
        val element: BloodNamedElementImpl?,
        val viaValue: Boolean = false,
        val isVariant: Boolean = false,
    )

    fun of(receiver: BloodReceiver): List<Member> = when (receiver) {
        is BloodReceiver.TypeQualifier -> staticMembers(receiver.type)
        is BloodReceiver.Value -> valueMembers(receiver.type)
        else -> emptyList()
    }

    /** Variants of an expected type, for `.Variant`. */
    fun variantsOf(type: BloodType): List<Member> = when (type) {
        is BloodType.Resolved -> type.decl.variants.mapNotNull(::declared)
        is BloodType.Builtin -> when (type.name) {
            "Option" -> listOf("Some", "None")
            "Result" -> listOf("Ok", "Err")
            else -> emptyList()
        }.map { Member(it, null, isVariant = true) }
        else -> emptyList()
    }

    private fun staticMembers(type: BloodType): List<Member> = when (type) {
        is BloodType.Resolved -> {
            val declaration = type.decl
            val result = ArrayList(variantsOf(type))
            if (declaration.kind in OPERATION_OWNERS) operations(declaration).mapNotNullTo(result, ::declared)
            companions(declaration).mapNotNullTo(result, ::declared)
            aliasTarget(type)?.let { result.addAll(staticMembers(it)) }
            result
        }
        is BloodType.Builtin -> variantsOf(type) + BloodVocabulary.BUILTIN_CONSTRUCTORS
            .filter { session.members.builtinStaticCallResult(type, it, emptyList()) != null }
            .map { Member(it, null) }
        else -> emptyList()
    }

    private fun valueMembers(type: BloodType): List<Member> {
        if (type !is BloodType.Resolved) {
            return BloodVocabulary.BUILTIN_MEMBERS
                .filter { session.members.builtinMemberType(type, it) != null }
                .map { Member(it, null) }
        }
        val declaration = type.decl
        val result = ArrayList<Member>()
        declaration.fields.mapNotNullTo(result, ::declared)
        if (declaration.kind in OPERATION_OWNERS) operations(declaration).mapNotNullTo(result) { declared(it, viaValue = true) }
        for (impl in implRecordsFor(declaration, session.file, session.snapshot)) {
            operations(impl.element).mapNotNullTo(result) { declared(it, viaValue = true) }
        }
        for (companion in companions(declaration)) {
            val name = companion.semanticName ?: continue
            if (companion.kind !== T.FN_DECL) continue
            // Only companions whose first parameter accepts this receiver are methods.
            val resolution = session.members.resolveMember(BloodReceiver.Value(type), name, session.file, session.model, true)
            if (resolution?.kind === BloodMemberKind.COMPANION) declared(companion, viaValue = true)?.let(result::add)
        }
        aliasTarget(type)?.let { result.addAll(valueMembers(it)) }
        result.add(Member("clone", null))
        return result
    }

    private fun operations(owner: PsiElement): List<BloodNamedElementImpl> =
        BloodPsiNav.directChildrenOfType(owner, T.OP_DECL).filterIsInstance<BloodNamedElementImpl>()

    /** The type behind an alias; `null` when [type] is not an alias. */
    private fun aliasTarget(type: BloodType.Resolved): BloodType? {
        if (type.decl.kind !== T.TYPE_ALIAS_DECL) return null
        return session.members.normalizeAliasType(type).takeIf { (it as? BloodType.Resolved)?.decl !== type.decl }
    }

    /** `fn Line.total`, `layer Greeter.Plain`, ... declared for [owner] and visible from the edited file. */
    private fun companions(owner: BloodNamedElementImpl): List<BloodNamedElementImpl> {
        val ownerName = BloodDeclarationPresentation.qualifiedName(owner) ?: return emptyList()
        fun matches(declaration: BloodTopLevelDecl): Boolean =
            declaration.ownerSegments.isNotEmpty() && declaration.qualifiedName == "$ownerName.${declaration.name}"

        val local = session.model.topLevel.filter(::matches)
        val other = session.snapshot?.run { visibleFrom(originalFile, declarations) }.orEmpty().filter {
            it.isPublic && it.file !== originalFile && it.file !== session.file && matches(it)
        }
        return (local + other).map { it.element }
    }

    private fun declared(element: BloodNamedElementImpl): Member? = declared(element, viaValue = false)

    private fun declared(element: BloodNamedElementImpl, viaValue: Boolean): Member? =
        element.semanticName?.let { Member(it, element, viaValue, element.isVariant) }

    private companion object {
        val OPERATION_OWNERS = setOf(T.TRAIT_DECL, T.SERVICE_DECL, T.LAYER_DECL)
    }
}
