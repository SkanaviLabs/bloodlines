// Copyright 2026 Stanislav Yurin, AI Security Engineering LLC d/b/a Skanavi Labs
// SPDX-License-Identifier: Apache-2.0

package org.bloodlang.intellij.semantics

import com.intellij.psi.PsiElement
import com.intellij.psi.util.CachedValueProvider
import com.intellij.psi.util.CachedValuesManager
import org.bloodlang.intellij.BloodTypes as T
import org.bloodlang.intellij.psi.BloodFile
import org.bloodlang.intellij.psi.BloodNamedElementImpl
import org.bloodlang.intellij.resolve.BloodFileModel
import org.bloodlang.intellij.resolve.BloodProjectIndex

/** One `impl ... for Target { fn op(...) }` block as seen by member resolution. */
class BloodImplRecord(
    val element: PsiElement,
    val file: BloodFile,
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
            val impls = ArrayList<BloodImplRecord>()
            collectImpls(file, file, impls)
            return BloodSemanticFileModel(file, impls)
        }

        private fun collectImpls(
            element: PsiElement,
            file: BloodFile,
            out: MutableList<BloodImplRecord>,
        ) {
            if (element.node?.elementType === T.IMPL_DECL) {
                parseImpl(element, file)?.let { out.add(it) }
            }
            var child = element.firstChild
            while (child != null) {
                collectImpls(child, file, out)
                child = child.nextSibling
            }
        }
    }
}

/** Parses the target path and generic parameter names of an `IMPL_DECL`. */
internal fun parseImpl(impl: PsiElement, file: BloodFile): BloodImplRecord? {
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
        targetPath = path,
        typeParamNames = BloodTypeSyntax.typeParamNamesOf(impl),
        targetStartIndex = start,
        targetEndIndex = end,
    )
}

/** The `impl` blocks whose target path resolves to [targetDecl]. */
internal fun implRecordsFor(
    targetDecl: BloodNamedElementImpl,
    refFile: BloodFile,
    snapshot: BloodProjectIndex.Snapshot?,
): List<BloodImplRecord> {
    val name = targetDecl.semanticName ?: return emptyList()
    val result = ArrayList<BloodImplRecord>(snapshot?.implsByTargetName?.get(name).orEmpty())
    // Always merge the local file models, so that impls resolve in files the
    // project index does not cover.
    for (file in setOfNotNull(refFile, targetDecl.containingFile as? BloodFile)) {
        for (impl in BloodSemanticFileModel.get(file).impls) {
            if (impl.targetPath.last() == name && result.none { it.element === impl.element }) result.add(impl)
        }
    }
    return result.filter { impl ->
        val target = BloodLookup.resolvePath(
            impl.targetPath, impl.element.textRange.startOffset, impl.file, BloodFileModel.get(impl.file), snapshot,
        )
        target?.element === targetDecl
    }
}
