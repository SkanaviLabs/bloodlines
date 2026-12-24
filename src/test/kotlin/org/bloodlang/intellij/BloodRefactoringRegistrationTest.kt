// Copyright 2026 Stanislav Yurin, AI Security Engineering LLC d/b/a Skanavi Labs
// SPDX-License-Identifier: Apache-2.0

package org.bloodlang.intellij

import com.intellij.ide.plugins.PluginManagerCore
import com.intellij.lang.LanguageAnnotators
import com.intellij.lang.LanguageRefactoringSupport
import com.intellij.openapi.actionSystem.ActionManager
import com.intellij.openapi.actionSystem.DefaultActionGroup
import com.intellij.openapi.extensions.PluginId
import com.intellij.refactoring.safeDelete.SafeDeleteProcessorDelegate
import org.bloodlang.intellij.highlighting.BloodAnnotator
import org.bloodlang.intellij.highlighting.BloodDuplicateDeclarationAnnotator
import org.bloodlang.intellij.refactoring.BloodRefactoringSupportProvider
import org.bloodlang.intellij.refactoring.delete.BloodSafeDeleteAction
import org.bloodlang.intellij.refactoring.delete.BloodSafeDeleteProcessorDelegate
import org.bloodlang.intellij.refactoring.extract.BloodExtractFunctionAction
import org.bloodlang.intellij.refactoring.extract.BloodExtractFunctionHandler
import org.bloodlang.intellij.refactoring.extract.BloodExtractVariableAction
import org.bloodlang.intellij.refactoring.extract.BloodIntroduceVariableHandler
import org.bloodlang.intellij.refactoring.extract.BloodRefactoringActionsGroup

/**
 * Smoke tests that the plugin descriptor (including the XInclude'd
 * `blood-refactoring.xml` fragment) is loaded and wires the Blood refactoring
 * extensions, actions and duplicate-declaration annotator into the platform.
 */
class BloodRefactoringRegistrationTest : BloodLightTestCase() {

    private val actionManager: ActionManager get() = ActionManager.getInstance()

    fun testPluginDescriptorIsLoadedWithIncludedRefactoringFragment() {
        val descriptor = PluginManagerCore.getPlugin(PluginId.getId("com.skanavi.bloodlines"))
        assertNotNull("Blood plugin descriptor must be loaded in the test runtime", descriptor)
        assertEquals("com.skanavi.bloodlines", descriptor!!.pluginId.idString)

        // Registered in blood-refactoring.xml, pulled in with xi:include.
        val delegate = SafeDeleteProcessorDelegate.EP_NAME.extensionList
            .filterIsInstance<BloodSafeDeleteProcessorDelegate>()
        assertEquals(
            "blood-refactoring.xml must contribute one safeDeleteProcessor delegate",
            1,
            delegate.size,
        )
    }

    fun testIncludedRefactoringActionsAndGroupAreRegistered() {
        val group = actionManager.getAction("BloodRefactoringsGroup")
        assertNotNull("BloodRefactoringsGroup from blood-refactoring.xml must be registered", group)
        assertTrue("BloodRefactoringsGroup must be a popup action group", group is BloodRefactoringActionsGroup)
        assertTrue(group is DefaultActionGroup)

        val childIds = (group as DefaultActionGroup).getChildren(actionManager)
            .mapNotNull { actionManager.getId(it) }
            .toSet()
        val expected = setOf("Blood.ExtractVariable", "Blood.ExtractFunction", "Blood.SafeDelete")
        assertTrue(
            "BloodRefactoringsGroup children were $childIds, expected to contain $expected",
            childIds.containsAll(expected),
        )

        assertTrue(
            "Blood.ExtractVariable must instantiate BloodExtractVariableAction",
            actionManager.getAction("Blood.ExtractVariable") is BloodExtractVariableAction,
        )
        assertTrue(
            "Blood.ExtractFunction must instantiate BloodExtractFunctionAction",
            actionManager.getAction("Blood.ExtractFunction") is BloodExtractFunctionAction,
        )
        assertTrue(
            "Blood.SafeDelete must instantiate BloodSafeDeleteAction",
            actionManager.getAction("Blood.SafeDelete") is BloodSafeDeleteAction,
        )
    }

    fun testDuplicateDeclarationAnnotatorIsRegisteredAlongsideSyntaxAnnotator() {
        val annotators = LanguageAnnotators.INSTANCE.allForLanguage(BloodLanguage)
        assertTrue(
            "BloodAnnotator must remain registered for Blood; got ${annotators.map { it.javaClass.name }}",
            annotators.any { it is BloodAnnotator },
        )
        assertEquals(
            "BloodDuplicateDeclarationAnnotator must be registered exactly once for Blood",
            1,
            annotators.count { it is BloodDuplicateDeclarationAnnotator },
        )
    }

    fun testRefactoringSupportProviderIsRegisteredAndWired() {
        val provider = LanguageRefactoringSupport.getInstance().forLanguage(BloodLanguage)
        assertTrue(
            "lang.refactoringSupport must resolve to BloodRefactoringSupportProvider, got ${provider.javaClass.name}",
            provider is BloodRefactoringSupportProvider,
        )
        assertTrue(
            "getIntroduceVariableHandler must return BloodIntroduceVariableHandler",
            provider.getIntroduceVariableHandler() is BloodIntroduceVariableHandler,
        )
        assertTrue(
            "getExtractMethodHandler must return BloodExtractFunctionHandler",
            provider.getExtractMethodHandler() is BloodExtractFunctionHandler,
        )

        configure(
            """
            fn keep() -> u64 { 1 }
            fn <caret>unused() -> u64 { 2 }
            fn main() -> u64 { keep() }
            """.trimIndent(),
        )
        val declaration = namedElementAtCaret()
        assertNotNull("Expected a Blood named declaration at the caret", declaration)

        assertTrue(
            "Rename capability must be preserved for named declarations",
            provider.isMemberInplaceRenameAvailable(declaration!!, null),
        )
        assertFalse(
            "The in-place rename that skips the rename processor must stay off",
            provider.isInplaceRenameAvailable(declaration, null),
        )
        assertTrue(
            "Safe Delete must be offered for declarations handled by BloodSafeDeleteProcessor",
            provider.isSafeDeleteAvailable(declaration),
        )
        assertFalse(
            "Safe Delete must not be offered for a PsiFile",
            provider.isSafeDeleteAvailable(myFixture.file),
        )

        val delegate = SafeDeleteProcessorDelegate.EP_NAME.extensionList
            .filterIsInstance<BloodSafeDeleteProcessorDelegate>()
            .single()
        assertTrue(
            "The registered Safe Delete delegate must handle the same Blood declaration",
            delegate.handlesElement(declaration),
        )
    }
}
