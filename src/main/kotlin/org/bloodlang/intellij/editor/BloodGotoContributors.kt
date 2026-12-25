// Copyright 2026 Stanislav Yurin, AI Security Engineering LLC d/b/a Skanavi
// SPDX-License-Identifier: Apache-2.0

package org.bloodlang.intellij.editor

import com.intellij.navigation.ChooseByNameContributorEx
import com.intellij.navigation.GotoClassContributor
import com.intellij.navigation.NavigationItem
import com.intellij.openapi.project.DumbAware
import com.intellij.openapi.project.Project
import com.intellij.psi.search.GlobalSearchScope
import com.intellij.util.Processor
import com.intellij.util.indexing.FindSymbolParameters
import com.intellij.util.indexing.IdFilter
import org.bloodlang.intellij.BloodTypes as T
import org.bloodlang.intellij.psi.BloodNamedElementImpl
import org.bloodlang.intellij.resolve.BloodFileModel
import org.bloodlang.intellij.resolve.BloodProjectIndex

/**
 * Go to Class / Go to Symbol over [BloodProjectIndex]. The index keeps a
 * workspace snapshot during dumb mode, so both work there too.
 */
abstract class BloodGotoContributorBase : ChooseByNameContributorEx, GotoClassContributor, DumbAware {

    protected abstract fun accepts(element: BloodNamedElementImpl): Boolean

    protected abstract val includesMembers: Boolean

    override fun processNames(processor: Processor<in String>, scope: GlobalSearchScope, filter: IdFilter?) {
        val project = scope.project ?: return
        val seen = HashSet<String>()
        processDeclarations(project, scope) { name, _ -> !seen.add(name) || processor.process(name) }
    }

    override fun processElementsWithName(
        name: String,
        processor: Processor<in NavigationItem>,
        parameters: FindSymbolParameters,
    ) {
        processDeclarations(parameters.project, parameters.searchScope) { candidate, element ->
            candidate != name || processor.process(element)
        }
    }

    override fun getQualifiedName(item: NavigationItem): String? =
        (item as? BloodNamedElementImpl)?.let(BloodDeclarationPresentation::qualifiedName)

    override fun getQualifiedNameSeparator(): String = "."

    private fun processDeclarations(
        project: Project,
        scope: GlobalSearchScope,
        consumer: (String, BloodNamedElementImpl) -> Boolean,
    ) {
        val snapshot = BloodProjectIndex.getInstance(project).snapshot() ?: return
        for (file in snapshot.files) {
            if (snapshot.isInPackageCopy(file)) continue
            if (!scope.contains(file.virtualFile ?: continue)) continue
            val model = BloodFileModel.get(file)
            for (declaration in model.topLevel) {
                if (accepts(declaration.element) && !consumer(declaration.name, declaration.element)) return
            }
            if (!includesMembers) continue
            for (member in model.members) {
                if (accepts(member.element) && !consumer(member.name, member.element)) return
            }
        }
    }
}

class BloodGotoClassContributor : BloodGotoContributorBase() {
    override val includesMembers: Boolean get() = false
    override fun accepts(element: BloodNamedElementImpl): Boolean = element.kind in T.TYPE_LIKE_KINDS
}

class BloodGotoSymbolContributor : BloodGotoContributorBase() {
    override val includesMembers: Boolean get() = true
    override fun accepts(element: BloodNamedElementImpl): Boolean = element.isTopLevelKind || element.isMemberDeclaration
}
