// Copyright 2026 Stanislav Yurin, AI Security Engineering LLC d/b/a Skanavi Labs
// SPDX-License-Identifier: Apache-2.0

package org.bloodlang.intellij

import com.intellij.openapi.application.ReadAction
import com.intellij.psi.PsiElement
import com.intellij.psi.PsiFile
import com.intellij.psi.util.PsiTreeUtil
import org.bloodlang.intellij.BloodTypes as T
import org.bloodlang.intellij.psi.BloodNamedElementImpl
import org.bloodlang.intellij.psi.BloodReferenceExprImpl
import org.bloodlang.intellij.psi.BloodVariantPayloadKind
import java.io.File

/**
 * Parser / PSI structure tests: the parser must consume realistic and even
 * malformed input without syntax errors while creating the expected named
 * elements, references and contextual-keyword markers.
 */
class BloodParserTest : BloodLightTestCase() {

    fun testRealisticExampleParsesWithoutErrors() {
        val code = plainDemoText()
        val file = configure(code)
        assertNoErrors(file)

        val named = namedElements(file)

        fun assertDecl(name: String, kind: com.intellij.psi.tree.IElementType) {
            val decl = named.firstOrNull { it.name == name && it.kind === kind }
            assertNotNull("Missing declaration $name of kind $kind", decl)
            assertNull("Declaration $name should live at top level", decl!!.parent?.let { p -> if (p is org.bloodlang.intellij.psi.BloodFile) null else p })
        }

        assertDecl("Line", T.STRUCT_DECL)
        assertDecl("Status", T.ENUM_DECL)
        assertDecl("MAX_LINES", T.CONST_DECL)
        assertDecl("PREFIX", T.CONST_DECL)
        assertDecl("TooBig", T.STRUCT_DECL)
        assertDecl("Priced", T.TRAIT_DECL)
        assertDecl("Greeter", T.SERVICE_DECL)
        assertDecl("Plain", T.LAYER_DECL)
        assertDecl("Quiet", T.BUNDLE_DECL)
        assertDecl("Percent", T.TYPE_ALIAS_DECL)
        assertDecl("price", T.FN_DECL)
        assertDecl("checked", T.FN_DECL)
        assertDecl("label", T.FN_DECL)

        // Owner segment of the companion function is a reference to the struct.
        val price = named.first { it.name == "price" && it.kind === T.FN_DECL }
        val ownerRef = PsiTreeUtil.findChildrenOfType(price, BloodReferenceExprImpl::class.java).firstOrNull { it.text == "Line" }
        assertNotNull("fn Line.price should reference Line", ownerRef)
        val ownerTarget = ReadAction.compute<PsiElement?, RuntimeException> { ownerRef!!.reference.resolve() }
        val lineDecl = named.first { it.name == "Line" && it.kind === T.STRUCT_DECL }
        assertEquals(lineDecl, ownerTarget)

        // Parameters and binders exist.
        val params = named.filter { it.kind === T.PARAM }.map { it.name }
        assertTrue("Expected parameter `l` of Line.price", params.contains("l"))
        assertTrue("Expected parameter `n` of checked", params.contains("n"))
        assertTrue("Expected parameter `name` of Greeter.greet (op inside service)", params.contains("name"))
        assertTrue("Expected parameter `x` of the trait operation", params.contains("x"))

        val binders = named.filter { it.kind === T.BINDER }.map { it.name }
        // `let r#type` reports its semantic name `type` via getName();
        // the raw spelling lives on nameIdentifier (covered in testRawIdentifierBinder).
        for (expected in listOf("status", "open", "text", "at", "count", "i", "bytes", "cstr", "ch", "who", "greeting", "type", "ratio", "note", "ok", "big")) {
            assertTrue("Expected binder `$expected`, got $binders", binders.contains(expected))
        }

        // Every identifier usage is wrapped in a reference node and resolving all
        // of them must not throw.
        val refs = references(file)
        assertTrue("Expected many identifier references", refs.size > 40)
        ReadAction.run<RuntimeException> {
            for (ref in refs) {
                ref.reference.resolve()
            }
        }

        // The file model exposes the namespace and top-level declarations.
        val model = ReadAction.compute<org.bloodlang.intellij.resolve.BloodFileModel, RuntimeException> {
            org.bloodlang.intellij.resolve.BloodFileModel.get(file)
        }
        assertEquals("shop.cart", model.namespaceAt(file.text.length - 1))
        assertEquals("shop.cart", model.topLevel.first { it.name == "Line" }.namespace)
        assertEquals(listOf("Greeter"), model.topLevel.first { it.name == "Plain" }.ownerSegments)
        assertTrue(model.topLevel.first { it.name == "Greeter" }.isPublic)
    }

    fun testCheckedInExampleMatchesDemoResource() {
        val example = File("examples/color-preview.blood")
        if (example.isFile) {
            assertEquals(
                "examples/color-preview.blood and the colour settings demo text must stay in sync",
                example.readText().trimEnd(),
                plainDemoText().trimEnd(),
            )
        }
    }

    fun testContextualKeywordsOnlyRecognisedInContext() {
        val code = """
            fn f(value: u64) -> u64 {
                let is = value + 1
                let type = is
                let catch = type + 1
                let obj = Foo { gap: catch }
                obj.is()
                catch
            }
        """.trimIndent()
        val file = configure(code)
        assertNoErrors(file)
        val contextual = PsiTreeUtil.findChildrenOfType(file, com.intellij.extapi.psi.ASTWrapperPsiElement::class.java)
            .filter { it.node.elementType === T.CONTEXTUAL_KEYWORD }
            .map { it.text }
        assertTrue("No contextual keyword should be highlighted in identifier positions, got $contextual", contextual.isEmpty())
        // The binders named like contextual words (is, type, catch, obj) are ordinary named binders.
        assertEquals(4, namedElements(file).count { it.kind === T.BINDER })
    }

    fun testContextualKeywordsInKeywordPositions() {
        val code = """
            pub fn f(x: u64) -> u64 fails { E } {
                let y = if x is 1 { x } else { 0 }
                for i in 0..y { }
                try { y } catch { _ => 0 }
            }
        """.trimIndent()
        val file = configure(code)
        assertNoErrors(file)
        val contextual = PsiTreeUtil.findChildrenOfType(file, com.intellij.extapi.psi.ASTWrapperPsiElement::class.java)
            .filter { it.node.elementType === T.CONTEXTUAL_KEYWORD }
            .map { it.text }
        assertEquals(listOf("pub", "fails", "is", "in", "try", "catch"), contextual)
    }

    fun testFieldsVariantsAreNamedAndLabelsStayUnreferenced() {
        val code = """
            struct Line {
                sku: str
                qty: u64 = 0
            }
            enum Shape {
                Empty
                Rect { w: u64, h: u64 }
            }
            fn f() -> u64 {
                let sku = "x"
                let l = Line { sku: sku, qty: 2 }
                l.qty
            }
        """.trimIndent()
        val file = configure(code)
        assertNoErrors(file)

        val named = namedElements(file)
        val fields = named.filter { it.kind === T.FIELD_DECL }
        assertEquals(listOf("sku", "qty", "w", "h"), fields.map { it.name })
        val variants = named.filter { it.kind === T.VARIANT_DECL }
        assertEquals(listOf("Empty", "Rect"), variants.map { it.name })

        // Struct-literal field labels remain plain leaves; the shorthand value is a
        // reference to the local `sku`.
        val refTexts = references(file).map { it.text }
        assertEquals(1, refTexts.count { it == "sku" })
        assertTrue(refTexts.contains("Line"))
        assertTrue(refTexts.contains("l"))

        // Field metadata is exposed for navigation and semantic inference.
        val qty = fields.first { it.name == "qty" }
        assertEquals("Line", qty.memberOwnerName)
        assertEquals(T.STRUCT_DECL, qty.memberOwnerKind)
        assertEquals("Line", qty.enclosingTypeName)
        assertEquals("Line.qty", qty.qualifiedMemberName)
        assertEquals("u64", qty.typeText)
        assertEquals(3, qty.typeRange?.length)

        val rect = variants.first { it.name == "Rect" }
        assertEquals("Shape", rect.memberOwnerName)
        assertEquals(BloodVariantPayloadKind.STRUCT, rect.variantPayloadKind)
        assertEquals(listOf("w", "h"), rect.variantFields.map { it.name })
        assertEquals(listOf("Shape", "Rect"), rect.variantFields.first().memberOwnerPath)
    }

    fun testStructFieldRawIdentifierAndVisibilityMetadata() {
        val code = """
            namespace shop
            struct Line {
                pub sku: str
                priv qty: u64 = 1
                r#type: usize
            }
        """.trimIndent()
        val file = configure(code)
        assertNoErrors(file)

        val fields = namedElements(file).filter { it.kind === T.FIELD_DECL }
        assertEquals(3, fields.size)
        val sku = fields.first { it.name == "sku" }
        assertFalse(sku.isPrivateDeclaration)
        assertEquals("str", sku.typeText)
        val qty = fields.first { it.name == "qty" }
        assertTrue(qty.isPrivateDeclaration)
        assertEquals("u64", qty.typeText)
        val rawType = fields.first { it.name == "type" }
        assertEquals("r#type", rawType.nameIdentifier?.text)
        assertEquals("type", rawType.semanticName)
        assertEquals("usize", rawType.typeText)

        val model = ReadAction.compute<org.bloodlang.intellij.resolve.BloodFileModel, RuntimeException> {
            org.bloodlang.intellij.resolve.BloodFileModel.get(file)
        }
        val fieldDecls = model.members.filter { it.isField }
        assertEquals(setOf("sku", "qty", "type"), fieldDecls.map { it.name }.toSet())
        assertEquals("shop.Line.qty", fieldDecls.first { it.name == "qty" }.qualifiedName)
        assertEquals(1, model.membersNamed("sku").size)
        assertEquals(1, model.membersNamed("qty").size)
        assertEquals(1, model.membersNamed("type").size)
        val line = model.topLevel.single { it.name == "Line" }.element
        assertEquals(3, model.membersOwnedBy(line).size)
    }

    fun testEnumVariantPayloadMetadata() {
        val code = """
            namespace shapes
            enum Status {
                Open
                Paid { at: u64, note: str = "" }
                Pt(u64, Option<u64>)
                Closed
            }
        """.trimIndent()
        val file = configure(code)
        assertNoErrors(file)

        val variants = namedElements(file).filter { it.kind === T.VARIANT_DECL }
        assertEquals(listOf("Open", "Paid", "Pt", "Closed"), variants.map { it.name })
        val open = variants.first { it.name == "Open" }
        assertEquals(BloodVariantPayloadKind.UNIT, open.variantPayloadKind)
        val paid = variants.first { it.name == "Paid" }
        assertEquals(BloodVariantPayloadKind.STRUCT, paid.variantPayloadKind)
        assertEquals(2, paid.variantFieldCount)
        assertEquals(listOf("at", "note"), paid.variantFields.map { it.name })
        assertEquals(listOf("u64", "str"), paid.variantFields.map { it.typeText })
        assertEquals("Paid", paid.variantFields.first().memberOwnerName)
        assertEquals(T.VARIANT_DECL, paid.variantFields.first().memberOwnerKind)
        assertEquals("Status", paid.variantFields.first().enclosingTypeName)
        val pt = variants.first { it.name == "Pt" }
        assertEquals(BloodVariantPayloadKind.TUPLE, pt.variantPayloadKind)
        assertEquals(listOf("u64", "Option<u64>"), pt.variantTupleTypeTexts)
        assertEquals(2, pt.variantFieldCount)
        assertEquals(BloodVariantPayloadKind.UNIT, variants.first { it.name == "Closed" }.variantPayloadKind)

        val model = ReadAction.compute<org.bloodlang.intellij.resolve.BloodFileModel, RuntimeException> {
            org.bloodlang.intellij.resolve.BloodFileModel.get(file)
        }
        val status = model.topLevel.single { it.name == "Status" }.element
        assertEquals(listOf("Open", "Paid", "Pt", "Closed"), status.variants.map { it.name })
        val statusMembers = model.membersOwnedBy(status)
        assertEquals(listOf("Open", "Paid", "Pt", "Closed"), statusMembers.map { it.name })
        assertTrue(statusMembers.all { it.ownerName == "Status" && it.ownerKind === T.ENUM_DECL })
        assertEquals("shapes.Status.Paid.at", model.membersNamed("at").single().qualifiedName)
    }

    fun testTraitServiceAndLayerOperationsAreNamedWithOwnerAndReturnType() {
        val code = """
            namespace effects
            pub trait Priced {
                fn price(x: Self) -> u64;
                fn r#type(y: Box<u64>) -> Vec<u64> needs { S } fails { E };
            }
            pub service Greeter default Greeter.Plain {
                fn greet(name: str) -> str;
            }
            pub layer Greeter.Plain: Greeter {
                fn greet(name: str) -> str { "hi $name" }
            }
        """.trimIndent()
        val file = configure(code)
        assertNoErrors(file)

        val ops = namedElements(file).filter { it.kind === T.OP_DECL }
        assertEquals(4, ops.size)
        val price = ops.first { it.name == "price" }
        assertEquals("Priced", price.memberOwnerName)
        assertEquals(T.TRAIT_DECL, price.memberOwnerKind)
        assertEquals("Priced", price.enclosingTypeName)
        assertEquals("Priced.price", price.qualifiedMemberName)
        assertEquals("u64", price.returnTypeText)
        assertEquals(listOf("x"), price.parameters.map { it.name })
        assertNotNull(price.returnTypeRange)
        val rawOp = ops.first { it.name == "type" }
        assertEquals("r#type", rawOp.nameIdentifier?.text)
        assertEquals("Vec<u64>", rawOp.returnTypeText)
        val rawParam = namedElements(file).first { it.kind === T.PARAM && it.name == "y" }
        assertEquals("Box<u64>", rawParam.typeText)
        assertTrue(ops.any { it.memberOwnerKind === T.SERVICE_DECL && it.name == "greet" })
        assertTrue(ops.any { it.memberOwnerKind === T.LAYER_DECL && it.name == "greet" && it.memberOwnerName == "Plain" })

        val layerGreet = ops.first { it.memberOwnerKind === T.LAYER_DECL }
        assertEquals("Greeter.Plain.greet", layerGreet.qualifiedMemberName)
        assertEquals("Greeter.Plain.greet", layerGreet.memberOwnerPath.joinToString(".") + ".greet")

        val model = ReadAction.compute<org.bloodlang.intellij.resolve.BloodFileModel, RuntimeException> {
            org.bloodlang.intellij.resolve.BloodFileModel.get(file)
        }
        val pt = model.membersNamed("price").single()
        assertEquals("u64", pt.returnTypeText)
        assertEquals("effects.Priced.price", pt.qualifiedName)
        val greetDecls = model.membersNamed("greet")
        assertEquals(2, greetDecls.size)
        assertEquals(setOf(T.SERVICE_DECL, T.LAYER_DECL), greetDecls.mapNotNull { it.ownerKind }.toSet())
    }

    fun testImplOperationOwnerMetadata() {
        val code = """
            trait Priced { fn price(x: Self) -> u64; }
            struct Line { qty: u64 }
            impl Priced for Line {
                fn price(x: Line) -> u64 { x.qty }
            }
        """.trimIndent()
        val file = configure(code)
        assertNoErrors(file)
        val ops = namedElements(file).filter { it.kind === T.OP_DECL }
        assertEquals(2, ops.size)
        val implOp = ops.first { it.memberOwnerKind === T.IMPL_DECL }
        assertEquals("price", implOp.name)
        assertEquals("u64", implOp.returnTypeText)
        assertEquals("price", implOp.qualifiedMemberName)
    }

    fun testPrivateModifierMarksDeclarationPrivate() {
        val file = configure(
            """
            namespace shop
            priv fn secret() -> u64 { 7 }
            priv struct Hidden { n: u64 }
            pub fn open() -> u64 { 1 }
            """.trimIndent(),
        )
        assertNoErrors(file)
        val model = ReadAction.compute<org.bloodlang.intellij.resolve.BloodFileModel, RuntimeException> {
            org.bloodlang.intellij.resolve.BloodFileModel.get(file)
        }
        assertTrue("priv fn should be private", model.topLevel.first { it.name == "secret" }.isPrivate)
        assertTrue("priv struct should be private", model.topLevel.first { it.name == "Hidden" }.isPrivate)
        assertTrue("pub fn should be public", model.topLevel.first { it.name == "open" }.isPublic)
    }

    fun testRawIdentifierBinder() {
        val code = """
            fn r#region(r#type: u64) -> u64 {
                let r#let = r#type + 1
                r#let
            }
        """.trimIndent()
        val file = configure(code)
        assertNoErrors(file)
        val named = namedElements(file)
        // getName() reports the semantic name; nameIdentifier keeps the raw spelling.
        val letBinder = named.first { it.kind === T.BINDER && it.nameIdentifier?.text == "r#let" }
        assertEquals("let", letBinder.name)
        assertEquals("let", letBinder.semanticName)
        assertEquals("r#let", letBinder.nameIdentifier?.text)
        val param = named.first { it.kind === T.PARAM && it.nameIdentifier?.text == "r#type" }
        assertEquals("type", param.name)
        assertEquals("type", param.semanticName)
        assertEquals("r#type", param.nameIdentifier?.text)
        val fn = named.first { it.kind === T.FN_DECL }
        assertEquals("region", fn.name)
        assertEquals("region", fn.semanticName)
        assertEquals("r#region", fn.nameIdentifier?.text)
        // Every raw identifier is one identifier token, not keyword + noise.
        assertTrue(references(file).any { it.text == "r#let" })
        assertTrue(references(file).any { it.text == "r#type" })
        assertEquals(1, references(file).count { it.text == "r#let" })
        assertEquals(1, references(file).count { it.text == "r#type" })
    }

    // ------------------------------------------------------------------
    // Expression type arguments (M1)
    // ------------------------------------------------------------------

    fun testExpressionTypeArgumentsDoNotResolveAsValueReferences() {
        val code = """
            fn f<T>(x: T) -> T { x }
            fn run(buf: u64) -> u64 {
                let buf = 1
                let u8 = 2
                f<buf<u8>>(buf) + f<u8>(u8)
            }
        """.trimIndent()
        val file = configure(code)
        assertNoErrors(file)
        val refs = references(file)

        // The type-head `buf` inside `<buf<u8>>` has no REFERENCE_EXPR; only the
        // value argument after `(` does.
        val bufRefs = refs.filter { it.text == "buf" }
        assertEquals(
            "Only the value argument buf should be a reference: ${bufRefs.map { it.textRange }}",
            1,
            bufRefs.size,
        )
        val parenOffset = file.text.indexOf("f<buf<u8>>(") + "f<buf<u8>>(".length
        assertEquals(
            "buf usage must be the value argument directly after `f<buf<u8>>(`",
            parenOffset,
            bufRefs.single().textRange.startOffset,
        )

        val angleStart = file.text.indexOf("<buf<u8>>")
        val angleEnd = angleStart + "<buf<u8>>".length
        assertTrue(
            "No REFERENCE_EXPR may live inside expression type arguments",
            refs.none { it.textRange.startOffset in angleStart until angleEnd },
        )

        // `f<u8>(u8)`: the `u8` inside `<...>` is a conservative plain leaf;
        // only the value argument is a reference.
        val secondCall = file.text.indexOf("f<u8>(u8)")
        val u8Refs = refs.filter { it.text == "u8" }
        assertEquals(1, u8Refs.size)
        assertTrue(
            "u8 usage must be the value argument after `f<u8>(`",
            u8Refs.single().textRange.startOffset > secondCall + "f<u8>(".length - 1,
        )
        assertTrue(
            "No REFERENCE_EXPR may live inside `<u8>`",
            refs.none {
                it.textRange.startOffset > secondCall &&
                    it.textRange.startOffset < secondCall + "f<u8>(".length
            },
        )
    }

    fun testGenericCallTypeParameterIsConservativelyUnresolved() {
        val code = """
            fn id<T>(x: T) -> T { x }
            fn caller<T>(x: T) -> T {
                let T = 0
                id<T>(x)
            }
        """.trimIndent()
        val file = configure(code)
        assertNoErrors(file)
        val refs = references(file)
        val call = file.text.lastIndexOf("id<T>(x)")
        val angleStart = call + "id".length
        val angleEnd = angleStart + "<T>".length
        // Conservative unresolved behavior: identifiers in expression type arguments
        // are plain leaves, so `<T>` cannot resolve to a value local named T.
        assertTrue(
            "T inside `<T>` must not be a reference",
            refs.none { it.text == "T" && it.textRange.startOffset in angleStart until angleEnd },
        )
        // The callee and the value argument are still references.
        assertTrue(refs.any { it.text == "id" && it.textRange.startOffset == call })
        val argOffset = call + "id<T>(".length
        assertTrue(refs.any { it.text == "x" && it.textRange.startOffset == argOffset })
    }

    // ------------------------------------------------------------------
    // Nested type heads (M2)
    // ------------------------------------------------------------------

    fun testNestedTypeHeadsAreContextualNotReferences() {
        val code = """
            trait Shape {}
            struct Box<T> { value: T }
            fn f(
                a: Box<dyn Shape>,
                b: Vec<buf<u8>>,
                c: [simd<u8, 32>; 4],
                d: Box<String>,
                e: Vec<Substring>,
            ) -> Box<dyn Shape> {
                let dyn = 1
                let buf = 2
                let simd = 3
                let String = 4
                let Substring = 5
                0
            }
        """.trimIndent()
        val file = configure(code)
        assertErrors(file, "`String` is not a type", "`Substring` is not a type")

        val contextual = PsiTreeUtil.findChildrenOfType(file, com.intellij.extapi.psi.ASTWrapperPsiElement::class.java)
            .filter { it.node.elementType === T.CONTEXTUAL_KEYWORD }
            .map { it.text }
        for (head in listOf("dyn", "buf", "simd", "String", "Substring")) {
            assertTrue("Expected `$head` to be a contextual type head in nested type position, got $contextual", contextual.contains(head))
        }

        val refs = references(file)
        for (head in listOf("dyn", "buf", "simd", "String", "Substring")) {
            assertTrue(
                "Type head `$head` must not become an ordinary reference",
                refs.none { it.text == head },
            )
        }
        // Non-head type names inside nested positions remain references as before.
        assertTrue(refs.any { it.text == "Shape" })
        assertEquals("buf and simd elements", 2, refs.count { it.text == "u8" })
    }

    // ------------------------------------------------------------------
    // Trailing closures / struct literals in control-flow headers (M5)
    // ------------------------------------------------------------------

    fun testHeaderTrailingClosuresAndStructLiteralsDoNotStealBody() {
        val code = """
            struct Point { x: u64 }
            fn f(xs: Vec<u64>, p: u64) -> u64 {
                let total = 0
                for x in xs.filter({ _ => true }) {
                    total += x
                }
                if xs.any({ p => p > 0 }) {
                    total += 1
                }
                while xs.any({ q => q > 0 }) {
                    total += 1
                }
                if p == Point { x: 1 } {
                    total += 1
                }
                match xs.find { r => r > 0 } {
                    .Some(v) => total += v,
                    .None => 0,
                }
                total
            }
        """.trimIndent()
        val file = configure(code)
        assertErrors(file, "a struct literal cannot be written unparenthesized", "cannot be written unparenthesized in a `match` header")
        val text = file.text
        val refs = references(file)

        fun ancestors(element: PsiElement): List<com.intellij.psi.tree.IElementType> {
            val result = ArrayList<com.intellij.psi.tree.IElementType>()
            var parent = element.parent
            while (parent != null && parent !is PsiFile) {
                result.add(parent.node.elementType)
                parent = parent.parent
            }
            return result
        }

        fun refAt(offset: Int, text: String): BloodReferenceExprImpl {
            val ref = refs.firstOrNull { it.textRange.startOffset == offset && it.text == text }
            assertNotNull("Expected reference `$text` at $offset", ref)
            return ref!!
        }

        // The `x` in the for body must be inside the FOR_EXPR body block, after `{ p }`.
        val forX = text.indexOf("total += x") + "total += ".length
        val forXRef = refAt(forX, "x")
        assertTrue("x usage must be inside FOR_EXPR, got ${ancestors(forXRef)}", ancestors(forXRef).contains(T.FOR_EXPR))
        assertTrue("x usage must be inside a BLOCK, got ${ancestors(forXRef)}", ancestors(forXRef).contains(T.BLOCK))

        // The closure `p` in `if xs.any { p => p > 0 }` is a binder in the condition,
        // and the if body carries its own BLOCK inside IF_EXPR.
        val ifStart = text.indexOf("if xs.any")
        val closureP = text.indexOf("xs.any({ p") + "xs.any({ ".length
        val condP = text.indexOf("p > 0")
        val condPRef = refAt(condP, "p")
        assertTrue("p usage must be inside CLOSURE, got ${ancestors(condPRef)}", ancestors(condPRef).contains(T.CLOSURE))
        assertTrue("p usage must be inside IF_EXPR, got ${ancestors(condPRef)}", ancestors(condPRef).contains(T.IF_EXPR))
        val ifBodyTotal = text.indexOf("total += 1", ifStart)
        assertTrue(
            "if body must be inside IF_EXPR",
            ancestors(refAt(ifBodyTotal, "total")).contains(T.IF_EXPR),
        )

        val whileStart = text.indexOf("while xs.any")
        val whileQ = text.indexOf("q > 0")
        val whileQRef = refAt(whileQ, "q")
        assertTrue("q usage must be inside CLOSURE, got ${ancestors(whileQRef)}", ancestors(whileQRef).contains(T.CLOSURE))
        assertTrue("q usage must be inside WHILE_EXPR, got ${ancestors(whileQRef)}", ancestors(whileQRef).contains(T.WHILE_EXPR))
        val whileBodyTotal = text.indexOf("total += 1", whileStart)
        assertTrue(
            "while body must be inside WHILE_EXPR",
            ancestors(refAt(whileBodyTotal, "total")).contains(T.WHILE_EXPR),
        )

        // Struct literal `Point { x: 1 }` in the condition must not become the if body.
        val structIfStart = text.indexOf("if p == Point")
        val structIfBodyTotal = text.indexOf("total += 1", structIfStart)
        assertTrue(
            "if body after a struct-literal condition must be inside IF_EXPR",
            ancestors(refAt(structIfBodyTotal, "total")).contains(T.IF_EXPR),
        )

        // Closure in the match scrutinee must not steal the match arms.
        val matchStart = text.indexOf("match xs.find")
        val matchR = text.indexOf("r > 0")
        val matchRRef = refAt(matchR, "r")
        assertTrue("r usage must be inside CLOSURE, got ${ancestors(matchRRef)}", ancestors(matchRRef).contains(T.CLOSURE))
        assertTrue("r usage must be inside MATCH_EXPR, got ${ancestors(matchRRef)}", ancestors(matchRRef).contains(T.MATCH_EXPR))
        val armV = text.indexOf("total += v") + "total += ".length
        val armVRef = refAt(armV, "v")
        assertTrue("v usage must be inside MATCH_ARM, got ${ancestors(armVRef)}", ancestors(armVRef).contains(T.MATCH_ARM))
        assertTrue("v usage must be inside MATCH_EXPR, got ${ancestors(armVRef)}", ancestors(armVRef).contains(T.MATCH_EXPR))

        // Binder scopes in the file model line up with the real bodies.
        val model = ReadAction.compute<org.bloodlang.intellij.resolve.BloodFileModel, RuntimeException> {
            org.bloodlang.intellij.resolve.BloodFileModel.get(file)
        }
        assertEquals(text.indexOf("for x in") + 4, model.resolveLocal("x", forX)?.declOffset)
        assertEquals(closureP, model.resolveLocal("p", condP)?.declOffset)
        assertEquals(text.indexOf("xs.any({ q") + "xs.any({ ".length, model.resolveLocal("q", whileQ)?.declOffset)
        assertEquals(text.indexOf("xs.find { r") + "xs.find { ".length, model.resolveLocal("r", matchR)?.declOffset)
        assertEquals(text.indexOf(".Some(v)") + 6, model.resolveLocal("v", armV)?.declOffset)
    }

    // ------------------------------------------------------------------
    // Named argument labels (L1)
    // ------------------------------------------------------------------

    fun testNamedArgumentLabelsAreNotReferences() {
        val code = """
            fn f() -> u64 {
                let max_concurrency = 2
                let hit = 0
                scope(max_concurrency = 2) { run() }
                all {
                    run()
                    race { run(), run() }
                }
                let value = 1
                value = 2
                value
            }
        """.trimIndent()
        val file = configure(code)
        assertNoErrors(file)
        val refs = references(file)

        // The label in `scope(max_concurrency = 2)` is a plain leaf, not a reference.
        assertEquals("max_concurrency labels must not be references", 0, refs.count { it.text == "max_concurrency" })
        assertEquals("hit label must not be a reference", 0, refs.count { it.text == "hit" })
        assertEquals("race head word must not be a reference", 0, refs.count { it.text == "race" })
        assertTrue("scope head word must not be a reference", refs.none { it.text == "scope" })

        // Ordinary assignments are untouched: `value = 2` keeps its target reference.
        val valueRefs = refs.filter { it.text == "value" }
        assertEquals("Assignment targets and uses of value remain references", 2, valueRefs.size)
        val assignmentTarget = file.text.indexOf("value = 2")
        val trailingUse = file.text.lastIndexOf("value")
        assertTrue(trailingUse > assignmentTarget)
        assertTrue(valueRefs.any { it.textRange.startOffset == assignmentTarget })
        assertTrue(valueRefs.any { it.textRange.startOffset == trailingUse })

        // Labels do not create named elements either.
        val named = namedElements(file)
        assertEquals(1, named.count { it.name == "max_concurrency" })
        assertEquals(1, named.count { it.name == "hit" })
        assertTrue("run callee remains a reference", refs.any { it.text == "run" })
    }

    // ------------------------------------------------------------------
    // Multiline ordinary strings (H1)
    // ------------------------------------------------------------------

    fun testMultilineStringContentCreatesNoBogusElementsOrReferences() {
        val code = """
            fn main() -> u64 {
                let local = 1
                let text = "first line
            fn bogus() {}
            let ghost = 1
            local
            last line"
                local
            }
        """.trimIndent()
        val file = configure(code)
        assertNoErrors(file)

        val named = namedElements(file)
        val names = named.map { it.name }.toSet()
        assertTrue("Multiline string content must not declare `bogus`: $names", !names.contains("bogus"))
        assertTrue("Multiline string content must not declare `ghost`: $names", !names.contains("ghost"))
        assertEquals(setOf("main", "local", "text"), names)

        val refs = references(file)
        assertTrue("`bogus` in the string must not be a reference", refs.none { it.text == "bogus" })
        assertTrue("`ghost` in the string must not be a reference", refs.none { it.text == "ghost" })
        val localRefs = refs.filter { it.text == "local" }
        assertEquals("Only the real `local` usage after the string is a reference", 1, localRefs.size)
        val closingQuote = file.text.indexOf("last line\"") + "last line".length
        assertTrue(
            "The local reference must follow the closing string quote",
            localRefs.single().textRange.startOffset > closingQuote,
        )
    }

    fun testParserIsTolerantOnMalformedInput() {
        val code = "fn ( { [ ) ] } let = if ((( struct enum @ ;; \"unterminated\n                @@@ r# struct fn\n"
        val file = configure(code)
        // Malformed input now reports syntax errors but must still consume the whole file.
        val errors = PsiTreeUtil.findChildrenOfType(file, com.intellij.psi.PsiErrorElement::class.java)
        assertTrue("Malformed input should report syntax errors", errors.isNotEmpty())
        assertEquals(code, file.text)
        val lastLeaf = file.node.lastChildNode
        assertNotNull(lastLeaf)
        assertEquals(code.length, lastLeaf!!.startOffset + lastLeaf.textLength)
    }

    fun testShebangAndCommentsAreSkipped() {
        val code = "#!/usr/bin/env blood\n// plain\n/// doc\nfn main() -> u8 { 0 }\n"
        val file = configure(code)
        assertNoErrors(file)
        val named = namedElements(file)
        assertEquals(listOf("main"), named.filter { it.kind === T.FN_DECL }.map { it.name })
    }
}
