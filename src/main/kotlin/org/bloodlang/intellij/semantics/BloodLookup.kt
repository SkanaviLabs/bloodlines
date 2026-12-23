package org.bloodlang.intellij.semantics

import com.intellij.psi.PsiFile
import org.bloodlang.intellij.resolve.BloodFileModel
import org.bloodlang.intellij.resolve.BloodProjectIndex
import org.bloodlang.intellij.resolve.BloodTopLevelDecl
import org.bloodlang.intellij.psi.BloodFile
import org.bloodlang.intellij.psi.BloodNamedElementImpl

/**
 * Name-lookup rules shared by the resolver and the semantic inference engine.
 *
 * These are the same disambiguation rules the plugin has always used:
 * same-file declarations win, ambiguous public cross-file declarations do not
 * resolve, private qualified items are only visible from their declaring file,
 * and companions are keyed by `namespace.Owner.name`.
 */
internal object BloodLookup {

    fun qualify(namespace: String, name: String): String =
        if (namespace.isEmpty()) name else "$namespace.$name"

    fun topLevelByQualified(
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

    fun pickSameNamespace(candidates: List<BloodTopLevelDecl>, file: PsiFile): BloodTopLevelDecl? {
        if (candidates.isEmpty()) return null
        val sameFile = candidates.filter { it.file === file }
        if (sameFile.size == 1) return sameFile[0]
        if (sameFile.size > 1) return null
        val public = candidates.filter { it.isPublic }
        if (public.size == 1) return public[0]
        if (public.size > 1) return null
        return if (candidates.size == 1) candidates[0] else null
    }

    fun pickQualified(candidates: List<BloodTopLevelDecl>, file: PsiFile): BloodTopLevelDecl? {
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

    fun pickCompanionDecl(candidates: List<BloodTopLevelDecl>, refFile: PsiFile): BloodTopLevelDecl? {
        if (candidates.isEmpty()) return null
        val sameRefFile = candidates.filter { it.file === refFile }
        if (sameRefFile.size == 1) return sameRefFile[0]
        if (sameRefFile.size > 1) {
            val public = sameRefFile.filter { it.isPublic }
            if (public.size == 1) return public[0]
            return null
        }
        val visible = candidates.filter { it.isPublic || it.file === refFile }
        val public = visible.filter { it.isPublic }
        if (public.size == 1) return public[0]
        if (public.size > 1) return null
        return if (visible.size == 1) visible[0] else null
    }

    fun ownerMatches(ownerSegments: List<String>, typeName: String, typeNamespace: String): Boolean {
        if (ownerSegments.isEmpty()) return false
        if (ownerSegments.size == 1) return ownerSegments[0] == typeName
        if (ownerSegments.last() != typeName) return false
        val prefix = ownerSegments.dropLast(1).joinToString(".")
        return prefix == typeNamespace
    }

    /** Namespace of a declaration, derived from its own file's model. */
    fun namespaceOf(element: com.intellij.psi.PsiElement): String {
        val file = element.containingFile as? BloodFile ?: return ""
        return BloodFileModel.get(file).namespaceAt(element.textRange.startOffset)
    }

    /** Canonical key for a top-level type-like declaration (`namespace[.Owner].name`). */
    fun declKey(decl: BloodNamedElementImpl): String {
        val name = decl.semanticName ?: return ""
        val owners = decl.ownerSegments
        val prefix = if (owners.isEmpty()) name else owners.joinToString(".") + "." + name
        return qualify(namespaceOf(decl), prefix)
    }

    fun sameNamespaceLookup(
        name: String,
        offset: Int,
        file: BloodFile,
        model: BloodFileModel,
        snapshot: BloodProjectIndex.Snapshot?,
    ): BloodTopLevelDecl? {
        val namespace = model.namespaceAt(offset)
        return pickSameNamespace(topLevelByQualified(qualify(namespace, name), file, model, snapshot), file)
    }

    fun qualifiedLookup(
        qualified: String,
        file: BloodFile,
        model: BloodFileModel,
        snapshot: BloodProjectIndex.Snapshot?,
    ): BloodTopLevelDecl? = pickQualified(topLevelByQualified(qualified, file, model, snapshot), file)

    /**
     * All top-level companion declarations owned by [targetDecl] with the given
     * member name (same namespace and matching owner path), before visibility
     * filtering.
     */
    fun companionsForType(
        targetDecl: BloodNamedElementImpl,
        memberName: String,
        refFile: BloodFile,
        refModel: BloodFileModel,
        snapshot: BloodProjectIndex.Snapshot?,
    ): List<BloodTopLevelDecl> {
        val targetName = targetDecl.semanticName ?: return emptyList()
        val targetFile = targetDecl.containingFile as? BloodFile ?: return emptyList()
        val targetNamespace = namespaceOf(targetDecl)
        val candidates = ArrayList<BloodTopLevelDecl>()
        snapshot?.byName?.get(memberName)?.let { candidates.addAll(it) }
        refModel.topLevel.filter { it.name == memberName }.forEach { decl ->
            if (candidates.none { it.element === decl.element }) candidates.add(decl)
        }
        val targetModel = BloodFileModel.get(targetFile)
        targetModel.topLevel.filter { it.name == memberName }.forEach { decl ->
            if (candidates.none { it.element === decl.element }) candidates.add(decl)
        }
        return candidates.filter { decl ->
            decl.namespace == targetNamespace && ownerMatches(decl.ownerSegments, targetName, targetNamespace)
        }
    }

    /**
     * Type resolution for a named type path in type position. Single segment
     * names resolve in the lexical namespace of the declaring file; dotted
     * paths resolve as an absolute qualified name (`shop.Line`).
     */
    fun resolveTypePath(
        segments: List<String>,
        offset: Int,
        file: BloodFile,
        model: BloodFileModel,
        snapshot: BloodProjectIndex.Snapshot?,
    ): BloodTopLevelDecl? {
        if (segments.isEmpty()) return null
        if (segments.size == 1) {
            return sameNamespaceLookup(segments[0], offset, file, model, snapshot)
        }
        return qualifiedLookup(segments.joinToString("."), file, model, snapshot)
    }
}
