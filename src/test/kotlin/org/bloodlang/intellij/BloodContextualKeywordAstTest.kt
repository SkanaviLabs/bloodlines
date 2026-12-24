// Copyright 2026 Stanislav Yurin, AI Security Engineering LLC d/b/a Skanavi Labs
// SPDX-License-Identifier: Apache-2.0

package org.bloodlang.intellij

import com.intellij.extapi.psi.ASTWrapperPsiElement
import com.intellij.psi.PsiElement
import com.intellij.psi.PsiFile
import com.intellij.psi.TokenType
import com.intellij.psi.tree.IElementType
import com.intellij.psi.util.PsiTreeUtil
import org.bloodlang.intellij.BloodTypes as T
import org.bloodlang.intellij.psi.BloodNamedElementImpl
import org.bloodlang.intellij.psi.BloodReferenceExprImpl

/**
 * Contextual-keyword AST tests: words such as `is`, `in`, `type`, `pub` and
 * `defer` must be wrapped as CONTEXTUAL_KEYWORD only in their keyword
 * positions and stay plain identifiers (binders, members, labels, paths,
 * raw identifiers) everywhere else, without syntax errors.
 */
class BloodContextualKeywordAstTest : BloodLightTestCase() {

    // ------------------------------------------------------------------
    // Helpers
    // ------------------------------------------------------------------

    private fun elementsOfType(type: IElementType, root: PsiFile = myFixture.file): List<PsiElement> =
        PsiTreeUtil.findChildrenOfType(root, ASTWrapperPsiElement::class.java)
            .filter { it.node.elementType === type }

    private fun elementsOfType(element: PsiElement, type: IElementType): List<PsiElement> =
        PsiTreeUtil.findChildrenOfType(element, ASTWrapperPsiElement::class.java)
            .filter { it.node.elementType === type }

    private fun referencesIn(element: PsiElement): List<BloodReferenceExprImpl> =
        PsiTreeUtil.findChildrenOfType(element, BloodReferenceExprImpl::class.java).toList()

    private fun significantChildren(parent: PsiElement): List<PsiElement> {
        val result = ArrayList<PsiElement>()
        var child = parent.firstChild
        while (child != null) {
            val type = child.node.elementType
            if (type !== T.WHITE_SPACE && type !== TokenType.WHITE_SPACE &&
                type !== T.LINE_COMMENT && type !== T.DOC_COMMENT && type !== T.SHEBANG
            ) {
                result.add(child)
            }
            child = child.nextSibling
        }
        return result
    }

    private fun directChildrenOfType(parent: PsiElement, type: IElementType): List<PsiElement> =
        significantChildren(parent).filter { it.node.elementType === type }

    private fun contextualTexts(file: PsiFile = myFixture.file): List<String> =
        elementsOfType(T.CONTEXTUAL_KEYWORD, file).map { it.text.trim() }

    private fun functionBlock(file: PsiFile, name: String): PsiElement {
        val fn = namedElements(file).firstOrNull { it.name == name && it.kind === T.FN_DECL }
        assertNotNull("Expected fn $name", fn)
        val block = directChildrenOfType(fn!!, T.BLOCK).singleOrNull()
        assertNotNull("FN_DECL $name must have a direct BLOCK child", block)
        return block!!
    }

    private fun assertResolvesToKind(offset: Int, kind: IElementType, expectedName: String) {
        val target = resolveAt(offset)
        assertTrue(
            "Expected reference at $offset to resolve to $kind $expectedName, got " +
                "${target?.javaClass?.simpleName}: ${target?.text}",
            target is BloodNamedElementImpl,
        )
        val named = target as BloodNamedElementImpl
        assertEquals("Resolved name at $offset", expectedName, named.name)
        assertEquals("Resolved kind at $offset", kind, named.kind)
    }

    // ------------------------------------------------------------------
    // Keyword positions
    // ------------------------------------------------------------------

    fun testContextualKeywordsWrappedInDeclarationModifierAndClausePositions() {
        val code = """
            pub linear struct Token { priv n: u64 }
            pub trait Priced { fn price(x: Self) -> u64; }
            pub service Greeter default Greeter.Plain { fn greet(name: str) -> str; }
            pub layer Greeter.Plain: Greeter { fn greet(name: str) -> str { "hi" } }
            pub bundle Quiet = { Greeter.Plain }
            type Percent = u64 where self <= 100
            impl Priced for Token { fn price(x: Token) -> u64 { x.n } }
            prop "property" { assert true }
            pub fn checked(n: u64) -> u64 from { n } needs { Greeter } fails { TooBig } { n }
            extern service Stats { fn hits() -> u64 = "hits"; }
        """.trimIndent()
        val file = configure(code)
        assertNoErrors(file)

        val wrapped = contextualTexts(file)
        val expected = listOf(
            "pub", "linear", "priv", "trait", "service", "default", "layer", "bundle",
            "type", "where", "impl", "prop", "assert", "needs", "fails", "from", "extern",
        )
        for (word in expected) {
            assertTrue("Expected `$word` to be wrapped as CONTEXTUAL_KEYWORD in a keyword position; got $wrapped", wrapped.contains(word))
        }

        // Those keyword positions must not also create value references.
        val keywordWords = expected.toSet() + setOf("test", "priv")
        val bogusRefs = references(file).filter { it.text in keywordWords }
        assertTrue("Keyword-position contextual words must not be REFERENCE_EXPR: ${bogusRefs.map { it.text }}", bogusRefs.isEmpty())

        // Type/service uses are references; top-level declaration names are NAME children instead.
        val refTexts = references(file).map { it.text }
        for (name in listOf("Token", "Priced", "Greeter", "Plain", "TooBig")) {
            assertTrue("Expected type/service reference `$name`, got $refTexts", refTexts.contains(name))
        }
        val named = namedElements(file).mapNotNull { it.name }.toSet()
        for (name in listOf("Token", "Priced", "Greeter", "Plain", "Quiet", "Percent", "Stats")) {
            assertTrue("Expected declaration name `$name`, got $named", named.contains(name))
        }
    }

    fun testContextualExpressionHeadWordsWrappedOnlyAsHeads() {
        val code = """
            fn f(x: u64, cond: bool) -> u64 {
                assert x > 0
                try { x } catch { _ => 0 }
                provide { Greeter } { x }
                scope(max_concurrency = 1) { x }
                fork { x }
                all { x, x }
                race { x, x }
                race_ok { x }
                with_timeout(10) { x }
                quote { ${'$'}x }
                defer drop()
                errdefer drop()
                if cond { fail TooBig { n: x } } else { x }
                x
            }
        """.trimIndent()
        val file = configure(code)
        assertNoErrors(file)

        val heads = listOf(
            "assert", "try", "catch", "provide", "scope", "fork", "all", "race",
            "race_ok", "with_timeout", "quote", "defer", "errdefer", "fail",
        )
        val wrapped = contextualTexts(file)
        for (word in heads) {
            assertTrue("Expected expression head `$word` to be a CONTEXTUAL_KEYWORD; got $wrapped", wrapped.contains(word))
        }
        // None of the head spellings becomes a value reference here.
        val bogusRefs = references(file).filter { it.text in heads }
        assertTrue("Expression heads must not be REFERENCE_EXPR: ${bogusRefs.map { it.text }}", bogusRefs.isEmpty())
        // The ordinary calls and variables remain references.
        val refTexts = references(file).map { it.text }
        assertTrue("Expected x/drop/Greeter/TooBig references, got $refTexts", refTexts.containsAll(listOf("x", "drop", "Greeter", "TooBig")))
    }

    fun testIsInCatchAndTypeHeadsKeywordPositions() {
        val code = """
            trait Shape {}
            struct Box<T> { value: T }
            fn f(
                x: Option<u64>, cond: bool,
                s: dyn Shape, a: buf<u8>, b: simd<u8, 32>, c: String, d: Substring,
            ) -> u64 {
                for i in a.len()..b.len() { }
                let ok = x is .Some(v)
                let t = x catch { _ => 0 }
                if x is .Some(w) && w > 0 { w } else { 0 }
            }
        """.trimIndent()
        val file = configure(code)
        assertErrors(file, "`String` is not a type", "`Substring` is not a type")

        val wrapped = contextualTexts(file)
        for (word in listOf("is", "in", "catch", "dyn", "buf", "simd", "String", "Substring")) {
            assertTrue("Expected keyword-position `$word` to be CONTEXTUAL_KEYWORD; got $wrapped", wrapped.contains(word))
        }
        assertTrue("Trait declaration head must be contextual: $wrapped", wrapped.contains("trait"))

        // Type-head words and operator words are never references in those positions.
        val keywordWords = setOf("is", "in", "catch", "dyn", "buf", "simd", "String", "Substring")
        val bogusRefs = references(file).filter { it.text in keywordWords }
        assertTrue("Keyword-position words must not be REFERENCE_EXPR: ${bogusRefs.map { it.text }}", bogusRefs.isEmpty())
        // Real type names and value bindings are still references.
        val refTexts = references(file).map { it.text }
        assertTrue("Expected shape/Option/bool/u8 references, got $refTexts", refTexts.containsAll(listOf("Shape", "Option", "bool", "u8")))
        assertTrue("Expected value references a, b, x and w", refTexts.containsAll(listOf("a", "b", "x", "w")))
        assertTrue(
            "Pattern binders v and w remain named binders, not references",
            namedElements(file).filter { it.kind === T.BINDER }.mapNotNull { it.name }.containsAll(listOf("v", "w")),
        )
    }

    // ------------------------------------------------------------------
    // Ordinary identifier positions
    // ------------------------------------------------------------------

    fun testContextualWordsAsLetBindersAndResolvedReferences() {
        val words = listOf(
            "is", "as", "in", "where", "from", "needs", "fails", "catch", "extern",
            "service", "layer", "bundle", "default", "trait", "impl", "type", "linear",
            "copy", "shareable", "pub", "prop",
        )
        val declarations = words.mapIndexed { index, word -> "let $word = ${index + 1}" }.joinToString("\n")
        val sum = words.joinToString(" + ")
        // A line-leading `is` would go on with the `let` before it.
        val code = "fn f() -> u64 {\n$declarations;\n$sum\n}"
        val file = configure(code)
        assertNoErrors(file)

        assertTrue(
            "Contextual words used as ordinary locals must not create CONTEXTUAL_KEYWORD wrappers: ${contextualTexts(file)}",
            contextualTexts(file).isEmpty(),
        )

        val binders = namedElements(file).filter { it.kind === T.BINDER }
        assertEquals("Every contextual word must be a plain BINDER", words.toSet(), binders.mapNotNull { it.name }.toSet())
        assertEquals("No duplicate or missing binders", words.size, binders.size)

        // Scope references to the function body block: the `u64` return type is also a reference.
        val block = functionBlock(file, "f")
        val refs = referencesIn(block)
        assertEquals("Final sum must reference every local exactly once", words.size, refs.size)
        assertEquals(words.toSet(), refs.map { it.text }.toSet())
        for (ref in refs) {
            assertResolvesToKind(ref.textRange.startOffset, T.BINDER, ref.text)
        }
    }

    fun testContextualWordsAsStructFieldsParamsMembersAndLabels() {
        val code = """
            struct Options {
                type: u64
                is: bool
                catch: u64
                in: u64
                as: u64
                default: u64
                from: u64
                defer: u64
                assert: u64
            }
            fn accept(type: u64, defer: u64, is: u64) -> u64 {
                type + defer + is
            }
            fn f(o: Options) -> u64 {
                let type = 1
                let is = 2
                let catch = 3
                let local = Options { type: type, is: is, catch: catch, in: 4, defer: 5, assert: 6 }
                let named = accept(type: 7, defer: 8, is: 9)
                let member = o.type + o.catch + o.in + o.as + o.default + o.from + o.defer + o.assert
                member
            }
        """.trimIndent()
        val file = configure(code)
        assertNoErrors(file)

        assertTrue(
            "No contextual word is in keyword position here, so no wrappers are expected: ${contextualTexts(file)}",
            contextualTexts(file).isEmpty(),
        )

        // Field declarations keep NAME nodes and semantic names.
        val fields = namedElements(file).filter { it.kind === T.FIELD_DECL }
        val expectedFields = listOf("type", "is", "catch", "in", "as", "default", "from", "defer", "assert")
        assertEquals(expectedFields, fields.mapNotNull { it.name })
        for (field in fields) {
            val nameNode = field.node.findChildByType(T.NAME)
            assertNotNull("FIELD_DECL ${field.text} must keep a direct NAME child", nameNode)
            assertEquals(field.name, nameNode!!.text.trim())
        }

        // Parameters named like contextual words are plain PARAM elements.
        val params = namedElements(file).filter { it.kind === T.PARAM }
        assertEquals(setOf("type", "defer", "is", "o"), params.mapNotNull { it.name }.toSet())
        val acceptBlock = functionBlock(file, "accept")
        val paramRefs = referencesIn(acceptBlock)
        assertEquals(setOf("type", "defer", "is"), paramRefs.map { it.text }.toSet())
        for (ref in paramRefs) {
            assertResolvesToKind(ref.textRange.startOffset, T.PARAM, ref.text)
        }

        // Struct-literal labels stay plain direct leaves; values are normal references.
        val construct = elementsOfType(T.CONSTRUCT_EXPR, file).firstOrNull { it.text.startsWith("Options") }
        assertNotNull("Expected Options CONSTRUCT_EXPR", construct)
        val literal = directChildrenOfType(construct!!, T.STRUCT_LITERAL).singleOrNull()
        assertNotNull("CONSTRUCT_EXPR must own a direct STRUCT_LITERAL", literal)
        val labels = significantChildren(literal!!).filter { it.node.elementType === T.IDENTIFIER }.map { it.text }
        assertEquals(listOf("type", "is", "catch", "in", "defer", "assert"), labels)
        for (label in labels) {
            assertTrue(
                "Literal label `$label` must not be a contextual keyword",
                elementsOfType(T.CONTEXTUAL_KEYWORD, file).none { it.text == label },
            )
        }
        val literalRefs = referencesIn(literal).filter { it.text in setOf("type", "is", "catch") }
        assertEquals(setOf("type", "is", "catch"), literalRefs.map { it.text }.toSet())
        for (ref in literalRefs) {
            assertResolvesToKind(ref.textRange.startOffset, T.BINDER, ref.text)
        }

        // Named-argument labels stay plain leaves and do not become references.
        val namedCall = elementsOfType(T.CALL_EXPR, file).firstOrNull { it.text.startsWith("accept(") }
        assertNotNull("Expected accept(...) call", namedCall)
        val argList = directChildrenOfType(namedCall!!, T.ARGUMENT_LIST).single()
        val namedArgs = directChildrenOfType(argList, T.NAMED_ARGUMENT)
        assertEquals(listOf("type", "defer", "is"), namedArgs.map { significantChildren(it).first().text })
        for (arg in namedArgs) {
            assertTrue(
                "Named-argument label must not be a reference: ${arg.text}",
                directChildrenOfType(arg, T.REFERENCE_EXPR).isEmpty(),
            )
        }

        // Member accesses keep flat PATH_EXPR callees/receivers with plain reference segments.
        val memberPath = elementsOfType(T.PATH_EXPR, file).firstOrNull { it.text == "o.type" }
        assertNotNull("Expected flat PATH_EXPR o.type", memberPath)
        assertEquals(listOf("o", "type"), directChildrenOfType(memberPath!!, T.REFERENCE_EXPR).map { it.text })
        for (member in listOf("o.catch", "o.in", "o.as", "o.default", "o.from", "o.defer", "o.assert")) {
            assertTrue(
                "Expected flat member path `$member`",
                elementsOfType(T.PATH_EXPR, file).any { it.text == member },
            )
        }

        val memberRef = referencesIn(functionBlock(file, "f")).first { it.text == "member" }
        assertResolvesToKind(memberRef.textRange.startOffset, T.BINDER, "member")
    }

    fun testExpressionHeadWordsAsLetBindersAndResolvedReferences() {
        val words = listOf(
            "assert", "fail", "scope", "fork", "all", "race",
            "race_ok", "with_timeout", "quote", "defer", "errdefer",
        )
        val declarations = words.mapIndexed { index, word -> "let $word = ${index + 1}" }.joinToString("\n")
        val sum = words.joinToString(" + ")
        val code = "fn f() -> u64 {\n$declarations\n$sum\n}"
        val file = configure(code)
        assertNoErrors(file)

        assertTrue(
            "Expression-head words used as locals and operands must not be wrapped: ${contextualTexts(file)}",
            contextualTexts(file).isEmpty(),
        )
        val binders = namedElements(file).filter { it.kind === T.BINDER }
        assertEquals("Every expression-head word must be a plain BINDER", words.toSet(), binders.mapNotNull { it.name }.toSet())
        // Scope references to the function body block: the `u64` return type is also a reference.
        val block = functionBlock(file, "f")
        val refs = referencesIn(block)
        assertEquals("Final sum must reference every local exactly once", words.size, refs.size)
        assertEquals(words.toSet(), refs.map { it.text }.toSet())
        for (ref in refs) {
            assertResolvesToKind(ref.textRange.startOffset, T.BINDER, ref.text)
        }
    }

    fun testRawIdentifiersNeverProduceContextualWrappers() {
        val code = """
            struct r#struct { r#type: u64, r#is: u64 }
            fn r#as(r#in: u64) -> u64 {
                let r#catch = r#in + 1
                let r#let = r#catch
                r#let
            }
        """.trimIndent()
        val file = configure(code)
        assertNoErrors(file)

        assertTrue(
            "Raw identifiers must not be wrapped as CONTEXTUAL_KEYWORD: ${contextualTexts(file)}",
            contextualTexts(file).isEmpty(),
        )

        val named = namedElements(file)
        val struct = named.first { it.kind === T.STRUCT_DECL }
        assertEquals("struct", struct.name)
        assertEquals("r#struct", struct.nameIdentifier?.text)
        val fields = named.filter { it.kind === T.FIELD_DECL }
        assertEquals(listOf("type", "is"), fields.mapNotNull { it.name })
        assertEquals(listOf("r#type", "r#is"), fields.map { it.nameIdentifier?.text })
        val fn = named.first { it.kind === T.FN_DECL }
        assertEquals("as", fn.name)
        assertEquals("r#as", fn.nameIdentifier?.text)
        val param = named.first { it.kind === T.PARAM && it.name == "in" }
        assertEquals("r#in", param.nameIdentifier?.text)
        val catchBinder = named.first { it.kind === T.BINDER && it.name == "catch" }
        assertEquals("r#catch", catchBinder.nameIdentifier?.text)
        val letBinder = named.first { it.kind === T.BINDER && it.name == "let" }
        assertEquals("r#let", letBinder.nameIdentifier?.text)

        // Raw identifier uses are ordinary references with raw spelling.
        val refs = referencesIn(functionBlock(file, "as"))
        val inRef = refs.first { it.text == "r#in" }
        assertResolvesToKind(inRef.textRange.startOffset, T.PARAM, "in")
        val catchRef = refs.first { it.text == "r#catch" }
        assertResolvesToKind(catchRef.textRange.startOffset, T.BINDER, "catch")
        val letRef = refs.first { it.text == "r#let" }
        assertResolvesToKind(letRef.textRange.startOffset, T.BINDER, "let")
    }
}
