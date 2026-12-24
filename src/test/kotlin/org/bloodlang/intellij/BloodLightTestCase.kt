// Copyright 2026 Stanislav Yurin, AI Security Engineering LLC d/b/a Skanavi
// SPDX-License-Identifier: Apache-2.0

package org.bloodlang.intellij

import com.intellij.openapi.application.ReadAction
import com.intellij.psi.PsiElement
import com.intellij.psi.PsiErrorElement
import com.intellij.psi.PsiFile
import com.intellij.psi.util.PsiTreeUtil
import com.intellij.testFramework.fixtures.BasePlatformTestCase
import org.bloodlang.intellij.psi.BloodFile
import org.bloodlang.intellij.psi.BloodNamedElementImpl
import org.bloodlang.intellij.psi.BloodReferenceExprImpl

/**
 * Shared helpers for Blood light tests.
 */
abstract class BloodLightTestCase : BasePlatformTestCase() {

    protected fun configure(code: String): BloodFile {
        return myFixture.configureByText(BloodFileType, code) as BloodFile
    }

    protected fun configureNamed(name: String, code: String): BloodFile {
        return myFixture.configureByText(name, code) as BloodFile
    }

    /** The [BloodReferenceExprImpl] wrapping the identifier under the caret, if any. */
    protected fun referenceAtCaret(): BloodReferenceExprImpl? {
        val leaf = myFixture.file.findElementAt(myFixture.caretOffset) ?: return null
        var element: PsiElement? = leaf
        while (element != null && element !is BloodReferenceExprImpl) {
            element = element.parent
        }
        return element as? BloodReferenceExprImpl
    }

    /** The nearest [BloodNamedElementImpl] ancestor of the token under the caret, if any. */
    protected fun namedElementAtCaret(): BloodNamedElementImpl? {
        var element: PsiElement? = myFixture.file.findElementAt(myFixture.caretOffset)
        while (element != null && element !is BloodNamedElementImpl) {
            element = element.parent
        }
        return element as? BloodNamedElementImpl
    }

    /** Requires exactly the syntax errors whose messages contain [fragments], in source order. */
    protected fun assertErrors(file: PsiFile, vararg fragments: String) {
        val messages = PsiTreeUtil.findChildrenOfType(file, PsiErrorElement::class.java).map { it.errorDescription }
        assertTrue(
            "Expected syntax errors ${fragments.toList()}, got $messages",
            messages.size == fragments.size && messages.zip(fragments).all { (message, fragment) -> fragment in message },
        )
    }

    protected fun resolveAtCaret(): PsiElement? = ReadAction.compute<PsiElement?, RuntimeException> {
        referenceAtCaret()?.reference?.resolve()
    }

    protected fun resolveAt(offset: Int): PsiElement? = ReadAction.compute<PsiElement?, RuntimeException> {
        val leaf = myFixture.file.findElementAt(offset) ?: return@compute null
        var element: PsiElement? = leaf
        while (element != null && element !is BloodReferenceExprImpl) {
            element = element.parent
        }
        (element as? BloodReferenceExprImpl)?.reference?.resolve()
    }

    protected fun assertResolvesToName(expected: String): BloodNamedElementImpl {
        val target = resolveAtCaret()
        assertNotNull("Expected the reference at caret to resolve", target)
        assertTrue(
            "Expected BloodNamedElementImpl but was ${target?.javaClass?.simpleName}: ${target?.text}",
            target is BloodNamedElementImpl,
        )
        val named = target as BloodNamedElementImpl
        assertEquals(expected, named.name)
        return named
    }

    protected fun assertUnresolved() {
        val target = resolveAtCaret()
        assertNull(
            "Expected no resolution but got ${target?.text} (${target?.javaClass?.simpleName})",
            target,
        )
    }

    protected fun namedElements(file: PsiFile = myFixture.file): List<BloodNamedElementImpl> =
        PsiTreeUtil.findChildrenOfType(file, BloodNamedElementImpl::class.java).toList()

    protected fun namedElementsByName(name: String, file: PsiFile = myFixture.file): List<BloodNamedElementImpl> =
        namedElements(file).filter { it.name == name }

    protected fun references(file: PsiFile = myFixture.file): List<BloodReferenceExprImpl> =
        PsiTreeUtil.findChildrenOfType(file, BloodReferenceExprImpl::class.java).toList()

    protected fun assertNoErrors(file: PsiFile = myFixture.file) {
        val errors = PsiTreeUtil.findChildrenOfType(file, PsiErrorElement::class.java)
        assertTrue(
            "Unexpected syntax errors: " + errors.joinToString { "'${it.errorDescription}'@${it.textRange}" },
            errors.isEmpty(),
        )
    }

    companion object {
        /** Loads the colour-settings demo text and removes its highlighting tags (`<ck>`, `<attr>`, ...). */
        fun plainDemoText(): String {
            val stream = BloodLightTestCase::class.java.getResourceAsStream("/org/bloodlang/intellij/blood-demo.txt")
                ?: error("blood-demo.txt resource is missing")
            val tagged = stream.use { it.readBytes().toString(Charsets.UTF_8) }
            return tagged.replace(Regex("</?[a-z]{2,4}>"), "")
        }

        fun taggedDemoText(): String {
            val stream = BloodLightTestCase::class.java.getResourceAsStream("/org/bloodlang/intellij/blood-demo.txt")
                ?: error("blood-demo.txt resource is missing")
            return stream.use { it.readBytes().toString(Charsets.UTF_8) }
        }
    }
}
