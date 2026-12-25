// Copyright 2026 Stanislav Yurin, AI Security Engineering LLC d/b/a Skanavi
// SPDX-License-Identifier: Apache-2.0

package org.bloodlang.intellij.run

import com.intellij.openapi.project.Project
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.psi.PsiElement
import com.intellij.psi.PsiFile
import com.intellij.psi.util.CachedValueProvider
import com.intellij.psi.util.CachedValuesManager
import com.intellij.psi.util.PsiModificationTracker
import com.intellij.psi.util.PsiTreeUtil
import com.intellij.testFramework.LightVirtualFile
import org.bloodlang.intellij.index.BloodPackages
import org.bloodlang.intellij.psi.BloodFile
import org.bloodlang.intellij.psi.BloodNamedElementImpl
import org.bloodlang.intellij.resolve.BloodFileModel
import org.bloodlang.intellij.resolve.BloodProjectIndex
import org.bloodlang.intellij.semantics.BloodPsiNav
import org.bloodlang.intellij.BloodTypes as T

/** What the `blood` command can run in a source file, and the names it knows these things by. */
internal object BloodRunTargets {

    /** `blood run` target: the qualified name of a function in a package, or a script file. */
    sealed interface Program {
        data class Entry(val name: String) : Program
        data class Script(val file: VirtualFile) : Program
    }

    /**
     * The directory to run `blood` in: the nearest one with a manifest. From a workspace member everything works,
     * including the member's own `entry`, and packages that the workspace does not list work only from there.
     * The main packages of Bloodshot are the exception: they look for their assets in the root of the checkout.
     */
    fun projectRoot(start: VirtualFile?): VirtualFile? =
        generateSequence(start) { it.parent }.firstOrNull { directory -> BloodPackages.MANIFESTS.any { directory.findChild(it) != null } }
            ?.let { BloodshotCheckout.rootOfPackage(it) ?: it }

    fun fileOnDisk(file: PsiFile): VirtualFile? = file.originalFile.virtualFile?.takeIf { it !is LightVirtualFile }

    // ------------------------------------------------------------------
    // Programs
    // ------------------------------------------------------------------

    /**
     * How to run [function], or `null` when `blood run` would refuse it. Only functions named `main` count, although
     * the command accepts others: an icon at every function without parameters would be noise.
     */
    fun program(function: PsiElement): Program? {
        if (function !is BloodNamedElementImpl || !isEntryPoint(function)) return null
        val file = function.containingFile as? BloodFile ?: return null
        val virtualFile = fileOnDisk(file)?.takeIf { it.name !in BloodPackages.MANIFESTS } ?: return null
        val namespace = BloodFileModel.get(file).namespaceAt(function.textRange.startOffset)
        // The compiler leaves test files out when it looks up an entry by name, and without a namespace there is no name.
        val byName = namespace.isNotEmpty() && !isTestFile(virtualFile.name) && projectRoot(virtualFile.parent) != null
        if (byName) return Program.Entry("$namespace.main")
        // As a script, any file starts at `main` of the namespace that it begins with.
        val first = generateSequence(file.firstChild) { it.nextSibling }.firstOrNull { !BloodPsiNav.isTrivia(it) }
        val scriptNamespace = first?.let { BloodFileModel.get(file).namespaceAt(it.textRange.startOffset) }.orEmpty()
        return if (namespace == scriptNamespace) Program.Script(virtualFile) else null
    }

    private fun isTestFile(name: String): Boolean =
        name == "tests.blood" || name.endsWith("_tests.blood") || name.endsWith("_spec.blood")

    /** The first function of [file] that can be run. */
    fun mainFunction(file: BloodFile): BloodNamedElementImpl? =
        generateSequence(file.firstChild) { it.nextSibling }
            .filterIsInstance<BloodNamedElementImpl>()
            .firstOrNull { program(it) != null }

    private fun isEntryPoint(function: BloodNamedElementImpl): Boolean =
        function.kind === T.FN_DECL &&
            function.parent is BloodFile &&
            function.semanticName == "main" &&
            function.ownerSegments.isEmpty() &&
            function.node.findChildByType(T.TYPE_PARAM_LIST) == null &&
            function.node.findChildByType(T.BLOCK) != null &&
            function.parameters.isEmpty() &&
            function.returnTypeText?.filterNot(Char::isWhitespace).let { it == null || it == "()" || it == "u8" }

    // ------------------------------------------------------------------
    // Tests
    // ------------------------------------------------------------------

    /** The `test` or `prop` declaration around [element]. */
    fun testAround(element: PsiElement): PsiElement? =
        PsiTreeUtil.findFirstParent(element) { it.node?.elementType === T.TEST_DECL && it.parent is BloodFile }

    /** The `test` or `prop` word, where the declaration has its icon and where navigation goes. */
    fun testKeyword(test: PsiElement): PsiElement? {
        val keyword = generateSequence(test.firstChild) { it.nextSibling }.firstOrNull { it.text == "test" || it.text == "prop" }
        return keyword?.let(PsiTreeUtil::getDeepestFirst)
    }

    /** `shop.adds twice` for `test "adds twice"` in `namespace shop`; `null` when Blood would not run it. */
    fun testName(test: PsiElement): String? {
        val file = test.containingFile as? BloodFile ?: return null
        // No process argument can hold a NUL character.
        val title = testTitle(test)?.takeIf { '\u0000' !in it } ?: return null
        val namespace = BloodFileModel.get(file).namespaceAt(test.textRange.startOffset)
        return if (namespace.isEmpty()) title else "$namespace.$title"
    }

    fun tests(file: BloodFile): List<PsiElement> = BloodPsiNav.directChildrenOfType(file, T.TEST_DECL)

    /** Whether `blood test` can run something of [file]: tests need a package. */
    fun hasRunnableTests(file: BloodFile): Boolean {
        val virtualFile = fileOnDisk(file) ?: return false
        return projectRoot(virtualFile.parent) != null && tests(file).any { testName(it) != null }
    }

    /** All tests of the project by qualified name. Packages that do not know each other may use the same names. */
    fun testsByName(project: Project): Map<String, List<PsiElement>> =
        CachedValuesManager.getManager(project).getCachedValue(project) {
            // The console opens the first of several tests, which should not be one in a copy of the package.
            val files = BloodProjectIndex.getInstance(project).snapshot()?.run { files.sortedBy(::isInPackageCopy) }.orEmpty()
            val tests = files.filter { it.isValid }.flatMap(::tests)
                .mapNotNull { test -> testName(test)?.let { it to test } }
                .groupBy({ it.first }, { it.second })
            CachedValueProvider.Result.create(tests, PsiModificationTracker.MODIFICATION_COUNT)
        }

    fun namespaceOf(test: PsiElement): String =
        BloodFileModel.get(test.containingFile as BloodFile).namespaceAt(test.textRange.startOffset)

    /** Titles are plain text: an interpolation in them is not evaluated, but escapes and `$$` are resolved. */
    private fun testTitle(test: PsiElement): String? {
        for (child in generateSequence(test.firstChild) { it.nextSibling }) {
            when (child.node.elementType) {
                T.RAW_STRING -> {
                    val quoted = child.text.removePrefix("r")
                    return quoted.trim('#').removeSurrounding("\"").ifEmpty { null }
                }
                T.STRING_LITERAL -> return literalText(child)?.ifEmpty { null }
                T.BLOCK, T.PARAM_LIST -> return null
            }
        }
        return null
    }

    private fun literalText(literal: PsiElement): String? {
        val text = literal.text
        val start = literal.firstChild?.takeIf { it.node.elementType === T.STRING_START } ?: return null
        val end = literal.lastChild?.takeIf { it.node.elementType === T.STRING_END } ?: return null
        if (start.text != "\"") return null
        return unescape(text.substring(start.textLength, text.length - end.textLength))
    }

    /** `null` for an escape that the compiler refuses. */
    internal fun unescape(text: String): String? {
        val result = StringBuilder(text.length)
        var index = 0
        while (index < text.length) {
            val char = text[index++]
            if (char == '$' && text.getOrNull(index) == '$') {
                result.append('$')
                index++
                continue
            }
            if (char != '\\') {
                result.append(char)
                continue
            }
            when (text.getOrNull(index++)) {
                'n' -> result.append('\n')
                'r' -> result.append('\r')
                't' -> result.append('\t')
                '0' -> result.append('\u0000')
                '"' -> result.append('"')
                '\'' -> result.append('\'')
                '\\' -> result.append('\\')
                'x' -> {
                    if (index + 2 > text.length) return null
                    val code = text.substring(index, index + 2).toIntOrNull(16) ?: return null
                    result.append(code.toChar())
                    index += 2
                }
                'u' -> {
                    val close = text.indexOf('}', index)
                    if (text.getOrNull(index) != '{' || close < 0) return null
                    val code = text.substring(index + 1, close).removePrefix("+").toIntOrNull(16) ?: return null
                    if (!Character.isValidCodePoint(code)) return null
                    result.appendCodePoint(code)
                    index = close + 1
                }
                else -> return null
            }
        }
        return result.toString()
    }
}
