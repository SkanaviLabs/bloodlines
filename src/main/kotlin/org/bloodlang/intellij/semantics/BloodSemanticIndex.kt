package org.bloodlang.intellij.semantics

import com.intellij.openapi.components.Service
import com.intellij.openapi.project.DumbService
import com.intellij.openapi.project.IndexNotReadyException
import com.intellij.openapi.project.Project
import com.intellij.openapi.roots.ProjectRootModificationTracker
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.psi.PsiElement
import com.intellij.psi.PsiManager
import com.intellij.psi.search.FileTypeIndex
import com.intellij.psi.search.GlobalSearchScope
import com.intellij.psi.util.CachedValue
import com.intellij.psi.util.CachedValueProvider
import com.intellij.psi.util.CachedValuesManager
import com.intellij.psi.util.PsiModificationTracker
import org.bloodlang.intellij.BloodFileType
import org.bloodlang.intellij.BloodTypes as T
import org.bloodlang.intellij.psi.BloodFile
import org.bloodlang.intellij.psi.BloodNamedElementImpl
import org.bloodlang.intellij.resolve.BloodFileModel

/** One `impl ... for Target { fn op(...) }` block as seen by member resolution. */
class BloodImplRecord(
    val element: PsiElement,
    val file: BloodFile,
    val namespace: String,
    /** Target type name path (owner path without generic arguments), e.g. `["shop", "Point"]`. */
    val targetPath: List<String>,
    val typeParamNames: List<String>,
    val targetStartIndex: Int,
    val targetEndIndex: Int,
)

/** Per-file cached semantic index (currently the impl blocks declared in the file). */
class BloodSemanticFileModel private constructor(
    val file: BloodFile,
    val impls: List<BloodImplRecord>,
) {
    companion object {
        fun get(file: BloodFile): BloodSemanticFileModel {
            val manager = CachedValuesManager.getManager(file.project)
            return manager.getCachedValue(
                file,
                CachedValueProvider<BloodSemanticFileModel> {
                    CachedValueProvider.Result.create(build(file), file)
                },
            )
        }

        private fun build(file: BloodFile): BloodSemanticFileModel {
            val model = BloodFileModel.get(file)
            val impls = ArrayList<BloodImplRecord>()
            collectImpls(file, file, model, impls)
            return BloodSemanticFileModel(file, impls)
        }

        private fun collectImpls(
            element: PsiElement,
            file: BloodFile,
            model: BloodFileModel,
            out: MutableList<BloodImplRecord>,
        ) {
            if (element.node?.elementType === T.IMPL_DECL) {
                parseImpl(element, file, model)?.let { out.add(it) }
            }
            var child = element.firstChild
            while (child != null) {
                collectImpls(child, file, model, out)
                child = child.nextSibling
            }
        }
    }
}

/** Parses the target path and generic parameter names of an `IMPL_DECL`. */
internal fun parseImpl(impl: PsiElement, file: BloodFile, model: BloodFileModel): BloodImplRecord? {
    val items = BloodPsiNav.significantChildren(impl)
    var start = -1
    // `impl Trait for Target` -> target starts after the `for` keyword.
    for (i in items.indices) {
        val el = items[i]
        if (el.node.elementType === T.KEYWORD && el.text == "for") {
            start = i + 1
            break
        }
    }
    if (start < 0) {
        // Inherent impl: `impl<T> Target { ... }`; skip the `impl` keyword and TYPE_PARAM_LIST.
        var i = 0
        if (i < items.size && (items[i].text == "impl" || items[i].node.elementType === T.CONTEXTUAL_KEYWORD)) i++
        if (i < items.size && items[i].node.elementType === T.TYPE_PARAM_LIST) i++
        start = i
    }
    if (start >= items.size) return null

    var end = items.size
    for (i in start until items.size) {
        val el = items[i]
        val type = el.node.elementType
        if (type === T.LBRACE || type === T.RBRACE) {
            end = i
            break
        }
        if (type === T.CONTEXTUAL_KEYWORD && (el.text == "where" || el.text == "from" || el.text == "fails" || el.text == "needs")) {
            end = i
            break
        }
        if (type === T.KEYWORD && el.text == "where") {
            end = i
            break
        }
    }

    val path = ArrayList<String>()
    var i = start
    while (i < end) {
        val el = items[i]
        val type = el.node.elementType
        val segment = when {
            type === T.REFERENCE_EXPR -> T.semanticName(el.text)
            type === T.CONTEXTUAL_KEYWORD -> T.semanticName(el.text.trim())
            type === T.KEYWORD && el.text == "Self" -> "Self"
            else -> null
        }
        if (segment != null) {
            path.add(segment)
            if (i + 1 < end && items[i + 1].node.elementType === T.DOT) {
                i += 2
                continue
            }
            break
        }
        break
    }
    if (path.isEmpty()) return null
    return BloodImplRecord(
        element = impl,
        file = file,
        namespace = model.namespaceAt(impl.textRange.startOffset),
        targetPath = path,
        typeParamNames = BloodTypeSyntax.typeParamNamesOf(impl),
        targetStartIndex = start,
        targetEndIndex = end,
    )
}

/**
 * Project-wide index of impl operations and declared type keys, cached like
 * [org.bloodlang.intellij.resolve.BloodProjectIndex] and with the same
 * dumb-mode fallback (local files only).
 */
@Service(Service.Level.PROJECT)
class BloodSemanticProjectIndex(private val project: Project) {

    class Snapshot(
        val implsByTypeKey: Map<String, List<BloodImplRecord>>,
        val typeKeys: Set<String>,
    )

    private val cachedSnapshot: CachedValue<Snapshot> =
        CachedValuesManager.getManager(project).createCachedValue({
            CachedValueProvider.Result.create(
                buildSnapshot(),
                PsiModificationTracker.MODIFICATION_COUNT,
                ProjectRootModificationTracker.getInstance(project),
                DumbService.getInstance(project).modificationTracker,
            )
        }, false)

    fun snapshot(): Snapshot? {
        if (project.isDisposed) return null
        if (DumbService.getInstance(project).isDumb) return null
        return try {
            cachedSnapshot.value
        } catch (e: IndexNotReadyException) {
            null
        }
    }

    private fun buildSnapshot(): Snapshot {
        val psiManager = PsiManager.getInstance(project)
        val files = bloodFiles().mapNotNull { psiManager.findFile(it) as? BloodFile }

        val typeKeys = HashSet<String>()
        for (file in files) {
            val model = BloodFileModel.get(file)
            for (decl in model.topLevel) {
                if (decl.kind in T.TYPE_LIKE_KINDS) typeKeys.add(BloodLookup.declKey(decl.element))
            }
        }

        val implsByKey = HashMap<String, MutableList<BloodImplRecord>>()
        for (file in files) {
            for (impl in BloodSemanticFileModel.get(file).impls) {
                val key = canonicalImplKey(impl, typeKeys)
                implsByKey.getOrPut(key) { ArrayList() }.add(impl)
            }
        }
        return Snapshot(implsByKey, typeKeys)
    }

    private fun bloodFiles(): Collection<VirtualFile> =
        FileTypeIndex.getFiles(BloodFileType, GlobalSearchScope.projectScope(project))

    companion object {
        fun getInstance(project: Project): BloodSemanticProjectIndex =
            project.getService(BloodSemanticProjectIndex::class.java)

        fun canonicalImplKey(impl: BloodImplRecord, typeKeys: Set<String>): String {
            val raw = impl.targetPath.joinToString(".")
            val full = BloodLookup.qualify(impl.namespace, raw)
            return when {
                raw in typeKeys -> raw
                full in typeKeys -> full
                else -> full
            }
        }
    }
}

/** Finds impl records targeting a declaration, with dumb-mode local fallback. */
internal fun implRecordsFor(
    targetDecl: BloodNamedElementImpl,
    refFile: BloodFile,
    snapshot: BloodSemanticProjectIndex.Snapshot?,
): List<BloodImplRecord> {
    val key = BloodLookup.declKey(targetDecl)
    val result = ArrayList<BloodImplRecord>()
    fun addFrom(list: List<BloodImplRecord>?) {
        if (list == null) return
        for (impl in list) {
            if (result.none { it.element === impl.element }) result.add(impl)
        }
    }
    if (snapshot != null) {
        addFrom(snapshot.implsByTypeKey[key])
    }
    // Always merge the local file models so an edit in the current file is seen
    // even before the project index refreshes, and so dumb mode still finds
    // same-file impls.
    for (file in listOf(refFile, targetDecl.containingFile as? BloodFile)) {
        if (file == null) continue
        val local = BloodSemanticFileModel.get(file).impls.filter { matchesKey(it, key) }
        addFrom(local)
    }
    return result
}

private fun matchesKey(impl: BloodImplRecord, key: String): Boolean {
    val raw = impl.targetPath.joinToString(".")
    val full = BloodLookup.qualify(impl.namespace, raw)
    return raw == key || full == key
}
