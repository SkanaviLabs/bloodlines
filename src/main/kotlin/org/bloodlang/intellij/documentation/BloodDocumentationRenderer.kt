// Copyright 2026 Stanislav Yurin, AI Security Engineering LLC d/b/a Skanavi
// SPDX-License-Identifier: Apache-2.0

package org.bloodlang.intellij.documentation

import com.intellij.lang.documentation.DocumentationMarkup
import com.intellij.markdown.utils.doc.DocMarkdownToHtmlConverter
import com.intellij.openapi.editor.colors.TextAttributesKey
import com.intellij.openapi.editor.richcopy.HtmlSyntaxInfoUtil
import com.intellij.openapi.util.text.HtmlChunk
import com.intellij.openapi.util.text.StringUtil
import com.intellij.psi.PsiElement
import com.intellij.psi.PsiFile
import com.intellij.psi.PsiWhiteSpace
import com.intellij.psi.util.PsiTreeUtil
import org.bloodlang.intellij.BloodLanguage
import org.bloodlang.intellij.BloodLexer
import org.bloodlang.intellij.BloodTypes as T
import org.bloodlang.intellij.editor.BloodDeclarationPresentation
import org.bloodlang.intellij.highlighting.BloodNameRoles
import org.bloodlang.intellij.highlighting.BloodSyntaxHighlighter
import org.bloodlang.intellij.highlighting.BloodTextAttributes
import org.bloodlang.intellij.psi.BloodFile
import org.bloodlang.intellij.psi.BloodNamedElementImpl
import org.bloodlang.intellij.psi.BloodReferenceExprImpl
import org.bloodlang.intellij.resolve.BloodFileModel
import org.bloodlang.intellij.semantics.BloodPsiNav
import org.bloodlang.intellij.semantics.BloodSemantics
import org.bloodlang.intellij.semantics.BloodType

/** HTML for Blood hover documentation: signature, doc comment, type at the usage, and container. */
internal object BloodDocumentationRenderer {

    fun documentation(element: BloodNamedElementImpl, usage: BloodReferenceExprImpl?): String = buildString {
        append(definitionBlock(definition(element)))
        docComment(element)?.let {
            append(DocumentationMarkup.CONTENT_START)
            append(DocMarkdownToHtmlConverter.convert(element.project, it, BloodLanguage))
            append(DocumentationMarkup.CONTENT_END)
        }
        usage?.let { typeAtUsage(element, it) }?.let {
            append(DocumentationMarkup.SECTIONS_START)
            append(DocumentationMarkup.SECTION_HEADER_START).append("Type here:").append(DocumentationMarkup.SECTION_SEPARATOR)
            append("<code>").append(Code().source(it).html()).append("</code>")
            append(DocumentationMarkup.SECTION_END)
            append(DocumentationMarkup.SECTIONS_END)
        }
        container(element)?.let {
            append(DocumentationMarkup.BOTTOM_ELEMENT.child(HtmlChunk.tag("code").addText(it)))
        }
    }

    fun typedNameDocumentation(name: String, type: String): String = definitionBlock(typedName(name, type))

    fun typedName(name: String, type: String): String = Code().source("$name: $type").html()

    private fun definitionBlock(html: String): String =
        DocumentationMarkup.DEFINITION_START + html + DocumentationMarkup.DEFINITION_END

    /** [type] for display, or `null` when any part of it is not known. */
    fun typeText(type: BloodType?): String? =
        type?.takeIf { it != BloodType.Never }?.displayName()?.takeIf { '?' !in it }

    // ------------------------------------------------------------------
    // Signatures
    // ------------------------------------------------------------------

    /** The declaration without its body, attributes and comments; types list their members. */
    fun definition(element: BloodNamedElementImpl): String {
        val code = Code()
        when (element.kind) {
            T.BINDER -> appendInferred(code, element)
            T.PARAM -> if (element.typeRange != null) code.elements(listOf(element)) else appendInferred(code, element)
            T.FN_DECL, T.OP_DECL -> {
                val header = header(element)
                val oneLine = Code().elements(header)
                if (oneLine.length <= MAX_LINE) return oneLine.html()
                code.elements(header, wrapParameters = true)
            }
            T.STRUCT_DECL, T.ENUM_DECL, T.TRAIT_DECL, T.SERVICE_DECL -> {
                code.elements(header(element))
                appendMembers(code, members(element))
            }
            T.LAYER_DECL, T.BUNDLE_DECL -> code.elements(header(element))
            T.CONST_DECL -> {
                val whole = Code().elements(BloodPsiNav.significantChildren(element).filterNot(::isLeftOut))
                if (whole.length <= MAX_LINE) return whole.html()
                val upToValue = BloodPsiNav.significantChildren(element).filterNot(::isLeftOut)
                    .takeWhile { it.node.elementType !== T.EQ }
                code.elements(upToValue).plain(" = …")
            }
            else -> code.elements(BloodPsiNav.significantChildren(element).filterNot(::isLeftOut))
        }
        return code.html()
    }

    private fun appendInferred(code: Code, element: BloodNamedElementImpl) {
        val name = element.nameIdentifier?.text ?: element.text
        val type = typeText(BloodSemantics.inferBindingType(element))
        code.source(if (type == null) name else "$name: $type")
    }

    /** Whether [element] is a binder or parameter with neither a declared nor an inferred type. */
    fun isBareName(element: BloodNamedElementImpl): Boolean = when (element.kind) {
        T.BINDER, T.PARAM -> element.typeRange == null && typeText(BloodSemantics.inferBindingType(element)) == null
        else -> false
    }

    private fun isLeftOut(child: PsiElement): Boolean =
        child.node.elementType === T.ATTRIBUTE || child.node.elementType === T.SEMICOLON

    /** Children up to the body. The braces of `needs { ... }` and `fails { ... }` belong to the header. */
    private fun header(element: PsiElement): List<PsiElement> {
        val result = ArrayList<PsiElement>()
        var clauseDepth = 0
        for (child in BloodPsiNav.significantChildren(element)) {
            if (isLeftOut(child)) continue
            val type = child.node.elementType
            if (clauseDepth > 0) {
                if (type === T.LBRACE) clauseDepth++
                if (type === T.RBRACE) clauseDepth--
            } else if (type === T.LBRACE && result.lastOrNull()?.text in BRACED_CLAUSES) {
                clauseDepth = 1
            } else if (type === T.LBRACE || type in BODY_TYPES) {
                break
            }
            result.add(child)
        }
        return result
    }

    private fun members(element: BloodNamedElementImpl): List<BloodNamedElementImpl> = when (element.kind) {
        T.STRUCT_DECL -> element.fields
        T.ENUM_DECL -> element.variants
        else -> BloodPsiNav.directChildrenOfType(element, T.OP_DECL).filterIsInstance<BloodNamedElementImpl>()
    }

    private fun appendMembers(code: Code, members: List<BloodNamedElementImpl>) {
        if (members.isEmpty()) return
        code.plain(" {")
        for (member in members.take(MAX_MEMBERS)) {
            code.plain("\n    ")
            if (member.isOperation) code.elements(header(member)) else code.elements(listOf(member))
        }
        if (members.size > MAX_MEMBERS) code.plain("\n    … ${members.size - MAX_MEMBERS} more")
        code.plain("\n}")
    }

    // ------------------------------------------------------------------
    // Everything below the signature
    // ------------------------------------------------------------------

    /** The type a generic field has where it is used, when that says more than its declaration. */
    private fun typeAtUsage(element: BloodNamedElementImpl, usage: BloodReferenceExprImpl): String? {
        if (element.kind !== T.FIELD_DECL) return null
        val declared = element.typeText?.replace(SPACE, "") ?: return null
        return typeText(BloodSemantics.inferTypeAt(usage))?.takeIf { it.replace(SPACE, "") != declared }
    }

    /** Namespace of a top-level declaration, or the owner of a member; `null` for local names. */
    fun container(element: BloodNamedElementImpl): String? {
        if (element.isLocalBinding) return null
        val impl = element.memberOwner?.takeIf { it.node.elementType === T.IMPL_DECL }
        if (impl != null) return BloodDeclarationPresentation.label(impl)
        if (element.isMemberDeclaration) {
            return BloodDeclarationPresentation.qualifiedName(element)?.substringBeforeLast('.', "")?.ifEmpty { null }
        }
        val file = element.containingFile as? BloodFile ?: return null
        return BloodFileModel.get(file).namespaceAt(element.textRange.startOffset).ifEmpty { null }
    }

    /** Markdown of the `///` lines directly above [element], which may be followed by attributes. */
    fun docComment(element: PsiElement): String? {
        val lines = ArrayDeque<String>()
        var leaf = PsiTreeUtil.prevLeaf(element)
        while (leaf != null) {
            val attribute = PsiTreeUtil.findFirstParent(leaf) { it is PsiFile || it.node.elementType === T.ATTRIBUTE }
            leaf = when {
                leaf is PsiWhiteSpace -> if (StringUtil.countNewLines(leaf.text) > 1) null else PsiTreeUtil.prevLeaf(leaf)
                leaf.node.elementType === T.DOC_COMMENT && startsLine(leaf) -> {
                    lines.addFirst(leaf.text.trimStart('/').removePrefix(" ").trimEnd())
                    PsiTreeUtil.prevLeaf(leaf)
                }
                attribute != null && attribute !is PsiFile -> PsiTreeUtil.prevLeaf(attribute)
                else -> null
            }
        }
        return lines.joinToString("\n").trim().ifEmpty { null }
    }

    /** False for a comment after code, which describes that code and not the next line. */
    private fun startsLine(comment: PsiElement): Boolean {
        val previous = PsiTreeUtil.prevLeaf(comment) ?: return true
        return previous is PsiWhiteSpace && ('\n' in previous.text || previous.textRange.startOffset == 0)
    }

    /** Collects highlighted code as HTML. Source whitespace collapses to single spaces. */
    private class Code {
        private val html = StringBuilder()
        private var afterSpace = true

        /** Number of visible characters. */
        var length = 0
            private set

        fun html(): String = html.toString()

        fun plain(text: String): Code = apply { append(text, null) }

        /** Text that is not in the PSI, such as an inferred type. */
        fun source(text: String): Code = apply {
            val lexer = BloodLexer()
            lexer.start(text)
            while (true) {
                val type = lexer.tokenType ?: break
                append(lexer.tokenText, highlighter.getTokenHighlights(type).firstOrNull())
                lexer.advance()
            }
        }

        /** [elements] are siblings in source order. */
        fun elements(elements: List<PsiElement>, wrapParameters: Boolean = false): Code = apply {
            var previousEnd = -1
            for (element in elements) {
                if (previousEnd >= 0 && element.textRange.startOffset > previousEnd) space()
                previousEnd = element.textRange.endOffset
                if (wrapParameters && element.node.elementType === T.PARAM_LIST) parameters(element) else leaves(element)
            }
        }

        private fun parameters(list: PsiElement) {
            plain("(")
            for (parameter in BloodPsiNav.significantChildren(list)) {
                when (parameter.node.elementType) {
                    T.LPAREN, T.RPAREN, T.COMMA -> continue
                }
                plain("\n    ")
                leaves(parameter)
                plain(",")
            }
            plain("\n)")
        }

        private fun leaves(root: PsiElement) {
            if (BloodPsiNav.isTrivia(root)) {
                space()
                return
            }
            if (root.node.elementType === T.ATTRIBUTE) return
            if (root.firstChild == null) {
                val type = root.node.elementType
                val key = if (root.parent?.node?.elementType === T.CONTEXTUAL_KEYWORD) {
                    BloodTextAttributes.CONTEXTUAL_KEYWORD
                } else {
                    BloodNameRoles.keyOf(root) ?: highlighter.getTokenHighlights(type).firstOrNull()
                }
                append(root.text, key)
                return
            }
            var child = root.firstChild
            while (child != null) {
                leaves(child)
                child = child.nextSibling
            }
        }

        private fun space() {
            if (!afterSpace) append(" ", null)
        }

        private fun append(text: String, key: TextAttributesKey?) {
            if (text.isEmpty()) return
            val escaped = StringUtil.escapeXmlEntities(text)
            if (key == null) html.append(escaped) else HtmlSyntaxInfoUtil.appendStyledSpan(html, key, escaped, 1f)
            length += text.length
            afterSpace = text.last().isWhitespace()
        }
    }

    private val highlighter = BloodSyntaxHighlighter()
    private val BODY_TYPES = setOf(T.BLOCK, T.FIELD_LIST, T.VARIANT_LIST)
    private val BRACED_CLAUSES = setOf("needs", "fails")
    private val SPACE = Regex("\\s+")
    private const val MAX_LINE = 100
    private const val MAX_MEMBERS = 20
}
