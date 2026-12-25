// Copyright 2026 Stanislav Yurin, AI Security Engineering LLC d/b/a Skanavi
// SPDX-License-Identifier: Apache-2.0

package org.bloodlang.intellij.semantics

import com.intellij.psi.PsiElement
import org.bloodlang.intellij.BloodTypes as T
import org.bloodlang.intellij.index.BloodDeclarationSelector
import org.bloodlang.intellij.psi.BloodFile
import org.bloodlang.intellij.psi.BloodNamedElementImpl
import org.bloodlang.intellij.resolve.BloodFileModel
import org.bloodlang.intellij.resolve.BloodProjectIndex
import org.bloodlang.intellij.resolve.BloodTopLevelDecl

/**
 * Name lookup shared by the resolver, type syntax and the inference engine.
 *
 * A dotted name is tried longest prefix first. Each prefix is read relative to
 * the namespace in effect, then as an absolute path; parent namespaces are never
 * searched, and a `std.` path is always absolute. A bare name inside a companion
 * (`fn Line.total`) also sees its siblings (`Line.price`). Which of several
 * declarations of one key wins is decided by [BloodDeclarationSelector] alone.
 */
internal object BloodLookup {

    /** A declaration named by the first [consumed] segments of a dotted name. */
    class HeadHit(val decl: BloodTopLevelDecl, val consumed: Int)

    fun qualify(namespace: String, name: String): String =
        if (namespace.isEmpty()) name else "$namespace.$name"

    private fun topLevelByQualified(
        qualified: String,
        model: BloodFileModel,
        snapshot: BloodProjectIndex.Snapshot?,
    ): List<BloodTopLevelDecl> {
        // The reference file's own model is always merged, so names resolve in a
        // file the project index does not cover.
        val indexed = snapshot?.declarationsNamed(qualified, model.file).orEmpty()
        val local = model.topLevelByQualifiedName[qualified].orEmpty()
        if (local.isEmpty()) return indexed
        if (indexed.isEmpty()) return local
        return indexed + local.filter { decl -> indexed.none { it.element === decl.element } }
    }

    /** Resolves the longest prefix of [segments] that names a declaration visible at [offset]. */
    fun resolveHead(
        segments: List<String>,
        offset: Int,
        file: BloodFile,
        model: BloodFileModel,
        snapshot: BloodProjectIndex.Snapshot?,
    ): HeadHit? {
        for (length in segments.size downTo 1) {
            val decl = resolvePrefix(segments, length, offset, file, model, snapshot) ?: continue
            // Report the owner of a companion (`Line` in `Line.total`), so that the owner segment
            // resolves too and the companion is reached as its member.
            if (length > 1 && decl.ownerSegments.isNotEmpty()) {
                val owner = resolvePrefix(segments, length - 1, offset, file, model, snapshot)
                if (owner != null && owner.kind in T.TYPE_LIKE_KINDS) return HeadHit(owner, length - 1)
            }
            return HeadHit(decl, length)
        }
        return null
    }

    /** Resolves the whole dotted name [segments] to one declaration. */
    fun resolvePath(
        segments: List<String>,
        offset: Int,
        file: BloodFile,
        model: BloodFileModel,
        snapshot: BloodProjectIndex.Snapshot?,
    ): BloodTopLevelDecl? =
        if (segments.isEmpty()) null else resolvePrefix(segments, segments.size, offset, file, model, snapshot)

    private fun resolvePrefix(
        segments: List<String>,
        length: Int,
        offset: Int,
        file: BloodFile,
        model: BloodFileModel,
        snapshot: BloodProjectIndex.Snapshot?,
    ): BloodTopLevelDecl? {
        val head = if (length == 1) segments[0] else segments.subList(0, length).joinToString(".")
        val absoluteOnly = segments.size > 1 && segments[0] == "std"
        val namespace = model.namespaceAt(offset)
        if (!absoluteOnly) {
            val relative = topLevelByQualified(qualify(namespace, head), model, snapshot)
            if (length == 1) {
                BloodDeclarationSelector.selectSameNamespace(relative, file).selected?.let { return it }
                val enclosing = model.topLevelAt(offset)
                if (enclosing != null && enclosing.isPublic && enclosing.bindingNamespace != namespace) {
                    val siblings = topLevelByQualified(qualify(enclosing.bindingNamespace, head), model, snapshot)
                    BloodDeclarationSelector.selectCompanion(siblings, file).selected?.let { return it }
                }
            } else {
                BloodDeclarationSelector.selectQualified(relative, file).selected?.let { return it }
            }
            if (namespace.isEmpty()) return null
        }
        val absolute = topLevelByQualified(head, model, snapshot)
        return BloodDeclarationSelector.selectQualified(absolute, file).selected
    }

    /** Declarations bound directly under [owner] with the given name, before visibility filtering. */
    fun companionsForType(
        owner: BloodNamedElementImpl,
        memberName: String,
        refModel: BloodFileModel,
        snapshot: BloodProjectIndex.Snapshot?,
    ): List<BloodTopLevelDecl> {
        val key = declKey(owner)
        if (key.isEmpty()) return emptyList()
        val companionKey = "$key.$memberName"
        val candidates = topLevelByQualified(companionKey, refModel, snapshot)
        val ownerFile = owner.containingFile as? BloodFile ?: return candidates
        val declaredWithOwner = BloodFileModel.get(ownerFile).topLevelByQualifiedName[companionKey].orEmpty()
        return candidates + declaredWithOwner.filter { decl -> candidates.none { it.element === decl.element } }
    }

    /** The declaration of the type that companion [fn] belongs to. */
    fun companionOwner(
        fn: BloodNamedElementImpl,
        file: BloodFile,
        snapshot: BloodProjectIndex.Snapshot?,
    ): BloodTopLevelDecl? {
        val model = BloodFileModel.get(file)
        val decl = model.topLevelAt(fn.textRange.startOffset) ?: return null
        val candidates = topLevelByQualified(decl.bindingNamespace, model, snapshot)
        return BloodDeclarationSelector.selectSameNamespace(candidates, file).selected
    }

    fun pickCompanion(candidates: List<BloodTopLevelDecl>, refFile: BloodFile): BloodTopLevelDecl? =
        BloodDeclarationSelector.selectCompanion(candidates, refFile).selected

    /** The key a top-level declaration is bound under (`namespace[.Owner].name`). */
    fun declKey(decl: PsiElement): String {
        val file = decl.containingFile as? BloodFile ?: return ""
        return BloodFileModel.get(file).topLevelAt(decl.textRange.startOffset)
            ?.takeIf { it.element === decl }?.qualifiedName.orEmpty()
    }
}
