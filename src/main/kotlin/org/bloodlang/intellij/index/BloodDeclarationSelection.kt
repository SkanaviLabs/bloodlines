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
 *  - unqualified same-namespace lookups prefer a same-file declaration, then a
 *    unique public declaration, then a unique declaration (including a private
 *    declaration in the same namespace);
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
        }
    }

    private fun candidateFiles(): String =
        candidates.map { "${it.qualifiedName}@${it.file.name}" }.distinct().sorted().joinToString()
}

/**
 * A group of duplicate top-level declarations sharing qualified name, kind
 * and visibility. [files] contains distinct file names and [filePaths] distinct
 * full paths, both sorted; declarations are sorted by file path then offset.
 */
data class DuplicateDeclarationGroup(
    val qualifiedName: String,
    val kind: IElementType,
    val visibility: BloodDeclarationVisibility,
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
    val kind: IElementType,
    val visibility: BloodDeclarationVisibility,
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
     *  2. otherwise a unique public declaration wins;
     *  3. otherwise a single same-namespace declaration (private allowed)
     *     resolves; duplicates remain unresolved.
     */
    fun selectSameNamespace(
        candidates: List<BloodTopLevelDecl>,
        referenceFile: PsiFile,
    ): BloodCandidateSelection {
        val ordered = deterministicOrder(candidates)
        if (ordered.isEmpty()) return unresolved(BloodSelectionMode.SAME_NAMESPACE_UNQUALIFIED, ordered, referenceFile, BloodSelectionReason.NO_CANDIDATES)

        val sameFile = ordered.filter { it.file === referenceFile }
        if (sameFile.size == 1) {
            return resolved(BloodSelectionMode.SAME_NAMESPACE_UNQUALIFIED, sameFile[0], ordered, referenceFile, BloodSelectionReason.SAME_FILE_UNIQUE)
        }
        if (sameFile.size > 1) {
            return unresolved(BloodSelectionMode.SAME_NAMESPACE_UNQUALIFIED, ordered, referenceFile, BloodSelectionReason.AMBIGUOUS_SAME_FILE_DUPLICATES)
        }

        val public = ordered.filter { it.isPublic }
        if (public.size == 1) {
            return resolved(BloodSelectionMode.SAME_NAMESPACE_UNQUALIFIED, public[0], ordered, referenceFile, BloodSelectionReason.PUBLIC_UNIQUE)
        }
        if (public.size > 1) {
            return unresolved(BloodSelectionMode.SAME_NAMESPACE_UNQUALIFIED, ordered, referenceFile, BloodSelectionReason.AMBIGUOUS_PUBLIC_DUPLICATES)
        }

        if (ordered.size == 1) {
            return resolved(BloodSelectionMode.SAME_NAMESPACE_UNQUALIFIED, ordered[0], ordered, referenceFile, BloodSelectionReason.SAME_NAMESPACE_PRIVATE_UNIQUE)
        }
        return unresolved(BloodSelectionMode.SAME_NAMESPACE_UNQUALIFIED, ordered, referenceFile, BloodSelectionReason.AMBIGUOUS_PRIVATE_DECLARATIONS)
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
        val ordered = deterministicOrder(candidates)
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
        val ordered = deterministicOrder(candidates)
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

        val visible = ordered.filter { it.isPublic || it.file === referenceFile }
        val public = visible.filter { it.isPublic }
        if (public.size == 1) {
            return resolved(BloodSelectionMode.COMPANION_MEMBER, public[0], ordered, referenceFile, BloodSelectionReason.COMPANION_PUBLIC_UNIQUE)
        }
        if (public.size > 1) {
            return unresolved(BloodSelectionMode.COMPANION_MEMBER, ordered, referenceFile, BloodSelectionReason.AMBIGUOUS_PUBLIC_DUPLICATES)
        }
        if (visible.size == 1) {
            return resolved(BloodSelectionMode.COMPANION_MEMBER, visible[0], ordered, referenceFile, BloodSelectionReason.COMPANION_SAME_FILE)
        }
        return unresolved(BloodSelectionMode.COMPANION_MEMBER, ordered, referenceFile, BloodSelectionReason.PRIVATE_NOT_VISIBLE_FROM_REFERENCE_FILE)
    }

    private fun deterministicOrder(candidates: List<BloodTopLevelDecl>): List<BloodTopLevelDecl> =
        candidates.sortedWith(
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
     * Finds duplicate declarations grouped by `(qualifiedName, kind, visibility)`.
     * A group is reported only when it contains more than one declaration.
     * Results and member lists are deterministically sorted.
     */
    fun findDuplicateGroups(byQualifiedName: Map<String, List<BloodTopLevelDecl>>): List<DuplicateDeclarationGroup> {
        val groups = ArrayList<DuplicateDeclarationGroup>()
        for ((qualified, declarations) in byQualifiedName) {
            if (declarations.size <= 1) continue
            val buckets = LinkedHashMap<Triple<String, IElementType, BloodDeclarationVisibility>, MutableList<BloodTopLevelDecl>>()
            for (decl in declarations) {
                val visibility = BloodDeclarationVisibility.of(decl)
                val key = Triple(qualified, decl.kind, visibility)
                buckets.getOrPut(key) { ArrayList() }.add(decl)
            }
            for ((key, members) in buckets) {
                if (members.size <= 1) continue
                val ordered = members.sortedWith(
                    compareBy<BloodTopLevelDecl> { it.file.virtualFile?.path ?: it.file.name }
                        .thenBy { it.element.textOffset },
                )
                val fileNames = ordered.map { it.file.name }.distinct().sorted()
                val filePaths = ordered.map { it.file.virtualFile?.path ?: it.file.name }.distinct().sorted()
                groups.add(
                    DuplicateDeclarationGroup(
                        qualifiedName = key.first,
                        kind = key.second,
                        visibility = key.third,
                        files = fileNames,
                        filePaths = filePaths,
                        declarations = ordered,
                    )
                )
            }
        }
        groups.sortWith(
            compareBy<DuplicateDeclarationGroup> { it.qualifiedName }
                .thenBy { it.kind.toString() }
                .thenBy { it.visibility.name },
        )
        return groups
    }

    fun findDuplicateGroups(declarations: Collection<BloodTopLevelDecl>): List<DuplicateDeclarationGroup> =
        findDuplicateGroups(declarations.groupBy { it.qualifiedName })

    /** Produces one annotation model item per duplicated declaration. */
    fun annotations(groups: List<DuplicateDeclarationGroup>): List<DuplicateDeclarationAnnotation> {
        val result = ArrayList<DuplicateDeclarationAnnotation>()
        for (group in groups) {
            val visibilityWord = if (group.visibility == BloodDeclarationVisibility.PUBLIC) "public" else "private"
            val kindWord = group.kind.toString().removeSuffix("_DECL").lowercase().ifEmpty { "top-level" }
            val message = "Duplicate $visibilityWord $kindWord declaration `${group.qualifiedName}` in ${group.files.joinToString()}"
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
