// Copyright 2026 Stanislav Yurin, AI Security Engineering LLC d/b/a Skanavi Labs
// SPDX-License-Identifier: Apache-2.0

package org.bloodlang.intellij.index

import com.intellij.psi.PsiFile
import com.intellij.psi.tree.IElementType
import org.bloodlang.intellij.resolve.BloodTopLevelDecl
import org.bloodlang.intellij.psi.BloodNamedElementImpl

/** Visibility of a top-level Blood declaration for resolution and diagnostics. */
enum class BloodDeclarationVisibility {
    PUBLIC,
    PRIVATE;

    companion object {
        fun of(declaration: BloodTopLevelDecl): BloodDeclarationVisibility =
            if (declaration.isPrivate) PRIVATE else PUBLIC
    }
}

/**
 * Which lookup rule produced a [BloodCandidateSelection]. The rules mirror the
 * Blood resolver's conservative visibility semantics:
 *
 *  - unqualified same-namespace lookups prefer a same-file declaration, then the
 *    package's own declaration (private included), then a unique public declaration
 *    of another package;
 *  - qualified lookups only use a private declaration from its declaring file;
 *  - companion/member lookups prefer a same-file companion, then a unique
 *    public companion, and never expose another file's private companion.
 *
 * When a rule cannot select exactly one legal declaration it returns `null`
 * with an explicit [BloodSelectionReason]; it never picks an arbitrary target
 * from an invalid duplicate group.
 */
enum class BloodSelectionMode {
    SAME_NAMESPACE_UNQUALIFIED,
    QUALIFIED_NAME,
    COMPANION_MEMBER,
}

/** Why a lookup resolved or stayed unresolved. */
enum class BloodSelectionReason {
    NO_CANDIDATES,

    /** Unique declaration in the reference file. */
    SAME_FILE_UNIQUE,

    /** Unique public declaration (cross-file). */
    PUBLIC_UNIQUE,

    /** Unique same-namespace declaration when no public one exists (private allowed unqualified). */
    SAME_NAMESPACE_PRIVATE_UNIQUE,

    /** Qualified lookup in the declaring file of a private declaration. */
    SAME_FILE_PRIVATE,

    /** Qualified lookup where the reference file also contains one of several public declarations. */
    SAME_FILE_AMONG_PUBLIC_DUPLICATES,

    /** Companion lookup: same-file companion wins. */
    COMPANION_SAME_FILE,

    /** Companion lookup: unique public companion. */
    COMPANION_PUBLIC_UNIQUE,

    /** Duplicate public declarations make the unqualified lookup invalid. */
    AMBIGUOUS_PUBLIC_DUPLICATES,

    /** Duplicate declarations inside the reference file make the lookup invalid. */
    AMBIGUOUS_SAME_FILE_DUPLICATES,

    /** Several non-public candidates, none unambiguously selectable. */
    AMBIGUOUS_PRIVATE_DECLARATIONS,

    /** Qualified lookup found only private declaration(s) in other files. */
    PRIVATE_NOT_VISIBLE_FROM_REFERENCE_FILE,

    /** Unqualified lookup found only private declaration(s) of other packages. */
    PRIVATE_IN_OTHER_PACKAGE,
}

/**
 * Result of a deterministic Blood candidate lookup, including the rationale
 * used by diagnostics and annotators.
 */
data class BloodCandidateSelection(
    val mode: BloodSelectionMode,
    val selected: BloodTopLevelDecl?,
    val reason: BloodSelectionReason,
    val candidates: List<BloodTopLevelDecl>,
    val referenceFile: String?,
) {
    val isResolved: Boolean get() = selected != null

    /** Human-readable explanation suitable for diagnostic messages or logs. */
    fun explanation(): String {
        val selectedText = selected?.let { "`${it.qualifiedName}` in ${it.file.name}" }
        return when (reason) {
            BloodSelectionReason.NO_CANDIDATES -> "No matching Blood declarations for ${mode.name.lowercase()} lookup."
            BloodSelectionReason.SAME_FILE_UNIQUE -> "Selected same-file declaration $selectedText."
            BloodSelectionReason.PUBLIC_UNIQUE -> "Selected unique public declaration $selectedText."
            BloodSelectionReason.SAME_NAMESPACE_PRIVATE_UNIQUE ->
                "Selected unique same-namespace declaration $selectedText (private declarations are visible unqualified)."
            BloodSelectionReason.SAME_FILE_PRIVATE -> "Selected private declaration $selectedText from its declaring file."
            BloodSelectionReason.SAME_FILE_AMONG_PUBLIC_DUPLICATES ->
                "Selected same-file declaration $selectedText among public duplicates."
            BloodSelectionReason.COMPANION_SAME_FILE -> "Selected same-file companion $selectedText."
            BloodSelectionReason.COMPANION_PUBLIC_UNIQUE -> "Selected unique public companion $selectedText."
            BloodSelectionReason.AMBIGUOUS_PUBLIC_DUPLICATES ->
                "Unresolved: public declarations are duplicated across files (${candidateFiles()})."
            BloodSelectionReason.AMBIGUOUS_SAME_FILE_DUPLICATES ->
                "Unresolved: duplicate declarations exist in the same file (${candidateFiles()})."
            BloodSelectionReason.AMBIGUOUS_PRIVATE_DECLARATIONS ->
                "Unresolved: several private declarations match (${candidateFiles()})."
            BloodSelectionReason.PRIVATE_NOT_VISIBLE_FROM_REFERENCE_FILE ->
                "Unresolved: private declaration(s) are only visible in their declaring file (${candidateFiles()})."
            BloodSelectionReason.PRIVATE_IN_OTHER_PACKAGE ->
                "Unresolved: private declaration(s) are only visible in their own package (${candidateFiles()})."
        }
    }

    private fun candidateFiles(): String =
        candidates.map { "${it.qualifiedName}@${it.file.name}" }.distinct().sorted().joinToString()
}

/**
 * A group of conflicting top-level declarations of one qualified name. [kind] and
 * [visibility] are `null` when the declarations differ in them. [files] contains
 * distinct file names and [filePaths] distinct full paths, both sorted;
 * declarations are sorted by file path then offset.
 */
data class DuplicateDeclarationGroup(
    val qualifiedName: String,
    val kind: IElementType?,
    val visibility: BloodDeclarationVisibility?,
    val files: List<String>,
    val filePaths: List<String>,
    val declarations: List<BloodTopLevelDecl>,
) {
    val count: Int get() = declarations.size
    val isPublic: Boolean get() = visibility == BloodDeclarationVisibility.PUBLIC
}

/** One diagnostic annotation model item for a duplicated declaration element. */
data class DuplicateDeclarationAnnotation(
    val element: BloodNamedElementImpl,
    val declaration: BloodTopLevelDecl,
    val message: String,
    val qualifiedName: String,
    val kind: IElementType?,
    val visibility: BloodDeclarationVisibility?,
    val files: List<String>,
)

/** Hook invoked with duplicate declaration groups when the project snapshot updates. */
fun interface BloodDuplicateDeclarationHook {
    fun onDuplicates(groups: List<DuplicateDeclarationGroup>)
}

/**
 * Deterministic Blood declaration selection and duplicate diagnostics.
 *
 * These helpers are pure functions over declaration candidates so both the
 * resolver and an annotator/inspection can share exactly the same rules.
 */
object BloodDeclarationSelector {

    fun select(
        candidates: List<BloodTopLevelDecl>,
        referenceFile: PsiFile,
        mode: BloodSelectionMode,
    ): BloodCandidateSelection = when (mode) {
        BloodSelectionMode.SAME_NAMESPACE_UNQUALIFIED -> selectSameNamespace(candidates, referenceFile)
        BloodSelectionMode.QUALIFIED_NAME -> selectQualified(candidates, referenceFile)
        BloodSelectionMode.COMPANION_MEMBER -> selectCompanion(candidates, referenceFile)
    }

    /**
     * Unqualified name in the same namespace:
     *  1. a unique declaration in the reference file wins;
     *  2. otherwise the reference file's package wins over other packages: its
     *     unique public declaration, or its single private one;
     *  3. otherwise a unique public declaration of another package resolves.
     *     Duplicates remain unresolved.
     */
    fun selectSameNamespace(
        candidates: List<BloodTopLevelDecl>,
        referenceFile: PsiFile,
    ): BloodCandidateSelection {
        val ordered = deterministicOrder(ownPackageFirst(candidates, referenceFile))
        if (ordered.isEmpty()) return unresolved(BloodSelectionMode.SAME_NAMESPACE_UNQUALIFIED, ordered, referenceFile, BloodSelectionReason.NO_CANDIDATES)

        val sameFile = ordered.filter { it.file === referenceFile }
        if (sameFile.size == 1) {
            return resolved(BloodSelectionMode.SAME_NAMESPACE_UNQUALIFIED, sameFile[0], ordered, referenceFile, BloodSelectionReason.SAME_FILE_UNIQUE)
        }
        if (sameFile.size > 1) {
            return unresolved(BloodSelectionMode.SAME_NAMESPACE_UNQUALIFIED, ordered, referenceFile, BloodSelectionReason.AMBIGUOUS_SAME_FILE_DUPLICATES)
        }

        val public = ordered.filter { it.isPublic }
        val private = ordered.filter { it.isPrivate && BloodPackages.samePackage(it.file, referenceFile) }
        val ownPublic = if (private.isEmpty()) {
            public
        } else {
            public.filter { BloodPackages.samePackage(it.file, referenceFile) }
        }
        return when {
            ownPublic.size == 1 ->
                resolved(BloodSelectionMode.SAME_NAMESPACE_UNQUALIFIED, ownPublic[0], ordered, referenceFile, BloodSelectionReason.PUBLIC_UNIQUE)
            ownPublic.size > 1 ->
                unresolved(BloodSelectionMode.SAME_NAMESPACE_UNQUALIFIED, ordered, referenceFile, BloodSelectionReason.AMBIGUOUS_PUBLIC_DUPLICATES)
            private.size == 1 ->
                resolved(BloodSelectionMode.SAME_NAMESPACE_UNQUALIFIED, private[0], ordered, referenceFile, BloodSelectionReason.SAME_NAMESPACE_PRIVATE_UNIQUE)
            private.isEmpty() ->
                unresolved(BloodSelectionMode.SAME_NAMESPACE_UNQUALIFIED, ordered, referenceFile, BloodSelectionReason.PRIVATE_IN_OTHER_PACKAGE)
            else ->
                unresolved(BloodSelectionMode.SAME_NAMESPACE_UNQUALIFIED, ordered, referenceFile, BloodSelectionReason.AMBIGUOUS_PRIVATE_DECLARATIONS)
        }
    }

    /**
     * Qualified spelling (`namespace.name` / `Type.member`):
     *  1. a unique public declaration wins;
     *  2. if public declarations are duplicated, a unique same-file public
     *     declaration is a legal deterministic tie-break;
     *  3. without public declarations, only a unique declaration in the
     *     reference file may use the qualified name (private declarations in
     *     other files stay invisible).
     */
    fun selectQualified(
        candidates: List<BloodTopLevelDecl>,
        referenceFile: PsiFile,
    ): BloodCandidateSelection {
        val ordered = deterministicOrder(ownPackageFirst(candidates, referenceFile))
        if (ordered.isEmpty()) return unresolved(BloodSelectionMode.QUALIFIED_NAME, ordered, referenceFile, BloodSelectionReason.NO_CANDIDATES)

        val public = ordered.filter { it.isPublic }
        if (public.size == 1) {
            return resolved(BloodSelectionMode.QUALIFIED_NAME, public[0], ordered, referenceFile, BloodSelectionReason.PUBLIC_UNIQUE)
        }
        if (public.size > 1) {
            val sameFilePublic = public.filter { it.file === referenceFile }
            if (sameFilePublic.size == 1) {
                return resolved(
                    BloodSelectionMode.QUALIFIED_NAME,
                    sameFilePublic[0],
                    ordered,
                    referenceFile,
                    BloodSelectionReason.SAME_FILE_AMONG_PUBLIC_DUPLICATES,
                )
            }
            return unresolved(BloodSelectionMode.QUALIFIED_NAME, ordered, referenceFile, BloodSelectionReason.AMBIGUOUS_PUBLIC_DUPLICATES)
        }

        val sameFile = ordered.filter { it.file === referenceFile }
        if (sameFile.size == 1) {
            return resolved(BloodSelectionMode.QUALIFIED_NAME, sameFile[0], ordered, referenceFile, BloodSelectionReason.SAME_FILE_PRIVATE)
        }
        if (sameFile.size > 1) {
            return unresolved(BloodSelectionMode.QUALIFIED_NAME, ordered, referenceFile, BloodSelectionReason.AMBIGUOUS_SAME_FILE_DUPLICATES)
        }
        return unresolved(BloodSelectionMode.QUALIFIED_NAME, ordered, referenceFile, BloodSelectionReason.PRIVATE_NOT_VISIBLE_FROM_REFERENCE_FILE)
    }

    /**
     * Companion / layer member lookup: mirrors the resolver's companion rules
     * without ever exposing another file's private companion.
     */
    fun selectCompanion(
        candidates: List<BloodTopLevelDecl>,
        referenceFile: PsiFile,
    ): BloodCandidateSelection {
        val ordered = deterministicOrder(ownPackageFirst(candidates, referenceFile))
        if (ordered.isEmpty()) return unresolved(BloodSelectionMode.COMPANION_MEMBER, ordered, referenceFile, BloodSelectionReason.NO_CANDIDATES)

        val sameRefFile = ordered.filter { it.file === referenceFile }
        if (sameRefFile.size == 1) {
            return resolved(BloodSelectionMode.COMPANION_MEMBER, sameRefFile[0], ordered, referenceFile, BloodSelectionReason.COMPANION_SAME_FILE)
        }
        if (sameRefFile.size > 1) {
            val public = sameRefFile.filter { it.isPublic }
            if (public.size == 1) {
                return resolved(BloodSelectionMode.COMPANION_MEMBER, public[0], ordered, referenceFile, BloodSelectionReason.COMPANION_SAME_FILE)
            }
            return unresolved(BloodSelectionMode.COMPANION_MEMBER, ordered, referenceFile, BloodSelectionReason.AMBIGUOUS_SAME_FILE_DUPLICATES)
        }

        val public = ordered.filter { it.isPublic }
        if (public.size == 1) {
            return resolved(BloodSelectionMode.COMPANION_MEMBER, public[0], ordered, referenceFile, BloodSelectionReason.COMPANION_PUBLIC_UNIQUE)
        }
        if (public.size > 1) {
            return unresolved(BloodSelectionMode.COMPANION_MEMBER, ordered, referenceFile, BloodSelectionReason.AMBIGUOUS_PUBLIC_DUPLICATES)
        }
        return unresolved(BloodSelectionMode.COMPANION_MEMBER, ordered, referenceFile, BloodSelectionReason.PRIVATE_NOT_VISIBLE_FROM_REFERENCE_FILE)
    }

    /** The reference file's package hides equal names of other packages, such as copies of itself. */
    private fun ownPackageFirst(candidates: List<BloodTopLevelDecl>, referenceFile: PsiFile): List<BloodTopLevelDecl> {
        if (candidates.size < 2) return candidates
        return candidates.filter { BloodPackages.samePackage(it.file, referenceFile) }.ifEmpty { candidates }
    }

    private fun deterministicOrder(candidates: List<BloodTopLevelDecl>): List<BloodTopLevelDecl> =
        if (candidates.size < 2) candidates else candidates.sortedWith(
            compareBy<BloodTopLevelDecl> { it.file.virtualFile?.path ?: it.file.name }
                .thenBy { it.element.textOffset }
                .thenBy { it.qualifiedName },
        )

    private fun resolved(
        mode: BloodSelectionMode,
        selected: BloodTopLevelDecl,
        candidates: List<BloodTopLevelDecl>,
        referenceFile: PsiFile,
        reason: BloodSelectionReason,
    ) = BloodCandidateSelection(mode, selected, reason, candidates, referenceFile.virtualFile?.path ?: referenceFile.name)

    private fun unresolved(
        mode: BloodSelectionMode,
        candidates: List<BloodTopLevelDecl>,
        referenceFile: PsiFile,
        reason: BloodSelectionReason,
    ) = BloodCandidateSelection(mode, null, reason, candidates, referenceFile.virtualFile?.path ?: referenceFile.name)
}

/** Builds duplicate declaration groups and annotator-model diagnostics. */
object BloodDeclarationDiagnostics {

    /**
     * Finds conflicting declarations. A package declares a qualified name once,
     * whatever the kind or visibility;
     * a private name in one package does not conflict with another package's.
     * Results and member lists are deterministically sorted.
     */
    fun findDuplicateGroups(byQualifiedName: Map<String, List<BloodTopLevelDecl>>): List<DuplicateDeclarationGroup> {
        val groups = ArrayList<DuplicateDeclarationGroup>()
        for ((qualified, declarations) in byQualifiedName) {
            if (declarations.size <= 1) continue
            for (members in conflictingSets(declarations)) {
                val ordered = members.sortedWith(
                    compareBy<BloodTopLevelDecl> { it.file.virtualFile?.path ?: it.file.name }
                        .thenBy { it.element.textOffset },
                )
                groups.add(
                    DuplicateDeclarationGroup(
                        qualifiedName = qualified,
                        kind = ordered.map { it.kind }.distinct().singleOrNull(),
                        visibility = ordered.map { BloodDeclarationVisibility.of(it) }.distinct().singleOrNull(),
                        files = ordered.map { it.file.name }.distinct().sorted(),
                        filePaths = ordered.map { it.file.virtualFile?.path ?: it.file.name }.distinct().sorted(),
                        declarations = ordered,
                    )
                )
            }
        }
        groups.sortWith(compareBy<DuplicateDeclarationGroup> { it.qualifiedName }.thenBy { it.filePaths.first() })
        return groups
    }

    /**
     * Declarations conflict within one package. A project can hold unrelated programs, such as
     * generated copies of a package, so equal names in different packages are no error here.
     * Without a `package.blood` nothing tells which files are built together, so only
     * declarations of the same file conflict.
     */
    private fun conflictingSets(declarations: List<BloodTopLevelDecl>): List<List<BloodTopLevelDecl>> =
        declarations.groupBy { BloodPackages.rootOf(it.file) ?: it.file }.values.filter { it.size > 1 }

    fun findDuplicateGroups(declarations: Collection<BloodTopLevelDecl>): List<DuplicateDeclarationGroup> =
        findDuplicateGroups(declarations.groupBy { it.qualifiedName })

    /** Produces one annotation model item per duplicated declaration. */
    fun annotations(groups: List<DuplicateDeclarationGroup>): List<DuplicateDeclarationAnnotation> {
        val result = ArrayList<DuplicateDeclarationAnnotation>()
        for (group in groups) {
            val words = listOfNotNull(
                "Duplicate",
                group.visibility?.name?.lowercase(),
                group.kind?.toString()?.removeSuffix("_DECL")?.lowercase(),
                "declaration",
            )
            val message = "${words.joinToString(" ")} `${group.qualifiedName}` in ${group.files.joinToString()}"
            for (decl in group.declarations) {
                result.add(
                    DuplicateDeclarationAnnotation(
                        element = decl.element,
                        declaration = decl,
                        message = message,
                        qualifiedName = group.qualifiedName,
                        kind = group.kind,
                        visibility = group.visibility,
                        files = group.files,
                    )
                )
            }
        }
        return result
    }
}
