package org.bloodlang.intellij.refactoring.extract

import com.intellij.openapi.command.WriteCommandAction
import com.intellij.openapi.editor.Document
import com.intellij.openapi.project.Project
import com.intellij.openapi.util.TextRange
import com.intellij.psi.PsiComment
import com.intellij.psi.PsiDocumentManager
import com.intellij.psi.PsiElement
import com.intellij.psi.PsiFile
import com.intellij.psi.PsiNameIdentifierOwner
import com.intellij.psi.PsiNamedElement
import com.intellij.psi.PsiWhiteSpace
import com.intellij.psi.tree.IElementType
import com.intellij.psi.util.PsiTreeUtil
import org.bloodlang.intellij.BloodFileType
import org.bloodlang.intellij.BloodTypes as T
import org.bloodlang.intellij.psi.BloodFile

/**
 * Shared, dependency-light PSI and text helpers for the Blood delete and
 * extract refactorings.
 *
 * The Blood parser deliberately does not build an expression AST, so the
 * refactorings work on token leaves, source offsets and the structural nodes
 * the parser does provide (`BLOCK`, `LET_DECL`, `FN_DECL`, ...). Whitespace
 * and comments are never rewritten except when a declaration is removed; raw
 * and block string tokens are always handled as atomic tokens so their content
 * is preserved verbatim.
 */
internal data class BloodToken(
    val type: IElementType,
    val text: String,
    val startOffset: Int,
    val endOffset: Int,
    val leaf: PsiElement,
) {
    val isComment: Boolean
        get() = type === T.LINE_COMMENT || type === T.DOC_COMMENT || type === T.SHEBANG || leaf is PsiComment

    val isWhitespace: Boolean
        get() = type === T.WHITE_SPACE || leaf is PsiWhiteSpace

    val semanticText: String
        get() = T.semanticName(text)
}

data class BloodTextEdit(
    val range: TextRange,
    val replacement: String = "",
)

internal object BloodRefactorText {

    private val PLAIN_IDENTIFIER = Regex("[A-Za-z_][A-Za-z0-9_]*")
    private val RAW_IDENTIFIER = Regex("r#[A-Za-z_][A-Za-z0-9_]*")
    private val INTEGER_SUFFIX = Regex("^[0-9][0-9_]*(?:[iu](?:8|16|32|64|size))$")
    private val FLOAT_SUFFIX = Regex("^[0-9][0-9_]*(?:\\.[0-9_]+)?(?:[eE][+-]?[0-9_]+)?(f32|f64)$")

    fun isValidIdentifier(name: String): Boolean {
        if (RAW_IDENTIFIER.matches(name)) return true
        if (name in T.HARD_KEYWORDS) return false
        return PLAIN_IDENTIFIER.matches(name)
    }

    fun semanticName(text: String): String = T.semanticName(text)

    fun isBloodFile(file: PsiFile?): Boolean =
        file is BloodFile || file?.fileType === BloodFileType

    fun lineStart(text: CharSequence, offset: Int): Int {
        val safe = offset.coerceIn(0, text.length)
        var i = safe
        while (i > 0 && text[i - 1] != '\n') i--
        return i
    }

    /** Offset of the line terminator (or end of text) for the line containing [offset]. */
    fun lineEnd(text: CharSequence, offset: Int): Int {
        val safe = offset.coerceIn(0, text.length)
        var i = safe
        while (i < text.length && text[i] != '\n') i++
        return i
    }

    /** Offset of the first character of the next line, or `text.length` at EOF. */
    fun nextLineStart(text: CharSequence, offset: Int): Int {
        val end = lineEnd(text, offset)
        return if (end < text.length) end + 1 else end
    }

    fun lineNumber(text: CharSequence, offset: Int): Int {
        val safe = offset.coerceIn(0, text.length)
        var line = 1
        var i = 0
        while (i < safe) {
            if (text[i] == '\n') line++
            i++
        }
        return line
    }

    fun isBlank(text: CharSequence, from: Int, to: Int): Boolean {
        val start = from.coerceIn(0, text.length)
        val end = to.coerceIn(start, text.length)
        var i = start
        while (i < end) {
            if (text[i] != ' ' && text[i] != '\t' && text[i] != '\r' && text[i] != '\n') return false
            i++
        }
        return true
    }

    fun isHorizontalWhitespace(c: Char): Boolean = c == ' ' || c == '\t' || c == '\r'

    fun leadingIndentOfLine(text: CharSequence, offset: Int): String {
        val start = lineStart(text, offset)
        var i = start
        while (i < text.length && (text[i] == ' ' || text[i] == '\t')) i++
        return text.substring(start, i)
    }

    fun isOnlyWhitespaceBeforeOnLine(text: CharSequence, offset: Int): Boolean =
        isBlank(text, lineStart(text, offset), offset)

    fun isOnlyWhitespaceAfterOnLine(text: CharSequence, offset: Int): Boolean =
        isBlank(text, offset, lineEnd(text, offset))

    fun snippet(text: CharSequence, start: Int, end: Int, maxLength: Int = 60): String {
        val from = start.coerceIn(0, text.length)
        val to = end.coerceIn(from, text.length)
        var chunk = text.substring(from, to).replace(Regex("\\s+"), " ").trim()
        if (chunk.length > maxLength) chunk = chunk.substring(0, maxLength - 1) + "…"
        return chunk
    }

    fun offsetOfLineAndColumn(text: CharSequence, offset: Int): Pair<Int, Int> {
        val safe = offset.coerceIn(0, text.length)
        val line = lineNumber(text, safe)
        val lineStart = lineStart(text, safe)
        return line to (safe - lineStart + 1)
    }

    /** Collapses a user's raw selection, trimming surrounding whitespace. */
    fun trimSelection(text: CharSequence, start: Int, end: Int): TextRange? {
        var s = start.coerceIn(0, text.length)
        var e = end.coerceIn(s, text.length)
        while (s < e && text[s].isWhitespace()) s++
        while (e > s && text[e - 1].isWhitespace()) e--
        return if (s < e) TextRange(s, e) else null
    }

    /**
     * Expands an empty selection (caret) to the identifier or literal under the
     * caret. Returns null when the caret is not on a usable token.
     */
    fun selectionForCaret(file: PsiFile, offset: Int): TextRange? {
        val text = file.text
        if (offset < 0 || offset > text.length) return null
        val probe = when {
            offset < text.length && !text[offset].isWhitespace() -> offset
            offset > 0 && !text[offset - 1].isWhitespace() -> offset - 1
            else -> return null
        }
        val leaf = file.findElementAt(probe) ?: return null
        if (isWhitespaceOrCommentLeaf(leaf)) return null
        // Prefer the full identifier token path for a bare reference expression.
        var element: PsiElement? = leaf
        while (element != null && element !is PsiFile) {
            if (element.node?.elementType === T.REFERENCE_EXPR) {
                return element.textRange
            }
            if (element.node?.elementType === T.STRING_LITERAL) {
                return element.textRange
            }
            if (element.node?.elementType === T.NAME) {
                return null
            }
            element = element.parent
        }
        val type = leaf.node?.elementType ?: return null
        if (type === T.IDENTIFIER ||
            type === T.INTEGER || type === T.FLOAT || type === T.CHAR ||
            type === T.STRING || type === T.RAW_STRING || type === T.BLOCK_STRING ||
            type === T.BYTE_STRING || type === T.C_STRING
        ) {
            return leaf.textRange
        }
        return null
    }

    fun isWhitespaceOrCommentLeaf(leaf: PsiElement): Boolean {
        if (leaf is PsiWhiteSpace || leaf is PsiComment) return true
        val type = leaf.node?.elementType
        return type === T.WHITE_SPACE || type === T.LINE_COMMENT || type === T.DOC_COMMENT || type === T.SHEBANG
    }

    fun isCommentLeaf(leaf: PsiElement): Boolean {
        if (leaf is PsiComment) return true
        val type = leaf.node?.elementType
        return type === T.LINE_COMMENT || type === T.DOC_COMMENT || type === T.SHEBANG
    }

    fun isWhitespaceLeaf(leaf: PsiElement): Boolean {
        if (leaf is PsiWhiteSpace) return true
        return leaf.node?.elementType === T.WHITE_SPACE
    }

    /**
     * All non-whitespace leaves (including comments) intersecting [start, end),
     * in source order.
     */
    fun tokensIn(root: PsiElement, start: Int, end: Int): List<BloodToken> {
        val result = ArrayList<BloodToken>()
        fun visit(element: PsiElement) {
            val range = element.textRange ?: return
            if (range.endOffset <= start || range.startOffset >= end) return
            val child = element.firstChild
            if (child == null) {
                val type = element.node?.elementType ?: return
                if (type === T.WHITE_SPACE || element is PsiWhiteSpace) return
                result.add(BloodToken(type, element.text, range.startOffset, range.endOffset, element))
                return
            }
            var current: PsiElement? = child
            while (current != null) {
                visit(current)
                current = current.nextSibling
            }
        }
        visit(root)
        return result
    }

    fun tokenAt(file: PsiFile, offset: Int): BloodToken? {
        val leaf = leafAt(file, offset) ?: return null
        val range = leaf.textRange
        val type = leaf.node?.elementType ?: return null
        return BloodToken(type, leaf.text, range.startOffset, range.endOffset, leaf)
    }

    fun leafAt(file: PsiFile, offset: Int): PsiElement? {
        val text = file.text
        if (offset < 0 || offset >= text.length) return null
        return file.findElementAt(offset)
    }

    fun leafAtOrBefore(file: PsiFile, offset: Int): PsiElement? {
        val probe = if (offset >= file.textLength) offset - 1 else offset
        if (probe < 0) return null
        return file.findElementAt(probe)
    }

    fun nextSignificantLeaf(leaf: PsiElement): PsiElement? {
        var current = PsiTreeUtil.nextLeaf(leaf)
        while (current != null && isWhitespaceOrCommentLeaf(current)) {
            current = PsiTreeUtil.nextLeaf(current)
        }
        return current
    }

    fun prevSignificantLeaf(leaf: PsiElement): PsiElement? {
        var current = PsiTreeUtil.prevLeaf(leaf)
        while (current != null && isWhitespaceOrCommentLeaf(current)) {
            current = PsiTreeUtil.prevLeaf(current)
        }
        return current
    }

    fun firstCodeLeaf(element: PsiElement): PsiElement? {
        var current: PsiElement? = element
        while (current != null) {
            if (current.firstChild == null) {
                if (!isWhitespaceOrCommentLeaf(current)) return current
                current = PsiTreeUtil.nextLeaf(current)
            } else {
                current = current.firstChild
            }
        }
        return null
    }

    fun lastCodeLeaf(element: PsiElement): PsiElement? {
        var current: PsiElement? = element
        while (current != null) {
            if (current.firstChild == null) {
                if (!isWhitespaceOrCommentLeaf(current)) return current
                current = PsiTreeUtil.prevLeaf(current)
            } else {
                current = current.lastChild
            }
        }
        return null
    }

    fun isInsideDeclarationName(leaf: PsiElement, file: PsiFile): Boolean {
        var current: PsiElement? = leaf
        while (current != null && current !is PsiFile) {
            val type = current.node?.elementType
            if (type === T.NAME) return true
            if (current is PsiNameIdentifierOwner) {
                val id = current.nameIdentifier
                if (id != null && id.textRange.contains(leaf.textRange)) return true
            }
            if (current.parent === file) break
            current = current.parent
        }
        return false
    }

    fun isInsideContextualKeyword(leaf: PsiElement): Boolean {
        var current: PsiElement? = leaf
        while (current != null && current !is PsiFile) {
            if (current.node?.elementType === T.CONTEXTUAL_KEYWORD) return true
            if (current.firstChild != null && current.node?.elementType !== T.REFERENCE_EXPR) break
            current = current.parent
        }
        return false
    }

    fun isInsideReferenceExpr(leaf: PsiElement): Boolean {
        var current: PsiElement? = leaf
        while (current != null && current !is PsiFile) {
            if (current.node?.elementType === T.REFERENCE_EXPR) return true
            if (current.firstChild != null) break
            current = current.parent
        }
        return false
    }

    fun declarationNameLeafOf(element: PsiElement): PsiElement? {
        val owner = element as? PsiNameIdentifierOwner ?: return null
        val id = owner.nameIdentifier ?: return null
        if (id.firstChild == null) return id
        // NAME wrappers hold the identifier as their first leaf.
        return firstCodeLeaf(id)
    }

    /**
     * Applies non-overlapping edits in a single write command, in descending
     * offset order so earlier ranges keep their offsets. Edits with the same
     * start apply the replacement before a zero-length insertion.
     */
    fun applyEdits(project: Project, commandName: String, file: PsiFile, edits: List<BloodTextEdit>): Boolean {
        if (edits.isEmpty()) return true
        var applied = false
        WriteCommandAction.runWriteCommandAction(project, commandName, null, Runnable {
            val document = PsiDocumentManager.getInstance(project).getDocument(file) ?: return@Runnable
            val length = document.textLength
            val sorted = edits
                .filter { it.range.startOffset >= 0 && it.range.endOffset <= length && it.range.startOffset <= it.range.endOffset }
                .sortedWith(compareByDescending<BloodTextEdit> { it.range.startOffset }
                    .thenByDescending { it.range.endOffset - it.range.startOffset })
            for (edit in sorted) {
                document.replaceString(edit.range.startOffset, edit.range.endOffset, edit.replacement)
            }
            PsiDocumentManager.getInstance(project).commitDocument(document)
            applied = true
        })
        return applied
    }

    fun applyDocumentEdits(project: Project, commandName: String, file: PsiFile, edits: List<BloodTextEdit>): Boolean =
        applyEdits(project, commandName, file, edits)

    /** Applies edits to an already obtained document inside an existing write command. */
    fun applyEditsToDocument(project: Project, document: Document, edits: List<BloodTextEdit>) {
        val length = document.textLength
        val sorted = edits
            .filter { it.range.startOffset >= 0 && it.range.endOffset <= length && it.range.startOffset <= it.range.endOffset }
            .sortedWith(compareByDescending<BloodTextEdit> { it.range.startOffset }
                .thenByDescending { it.range.endOffset - it.range.startOffset })
        for (edit in sorted) {
            document.replaceString(edit.range.startOffset, edit.range.endOffset, edit.replacement)
        }
        PsiDocumentManager.getInstance(project).commitDocument(document)
    }
}

internal object BloodTokenRules {

    private val FORBIDDEN_START_KEYWORDS = setOf(
        "let", "return", "break", "continue", "recur", "else", "fn", "struct", "enum",
        "const", "test", "priv", "namespace", "view", "mut", "move", "requires", "ensures",
        "for", "while", "region",
    )

    /** Pieces of an interpolated string; only a complete START..END group is a value. */
    val STRING_PIECE_TYPES: Set<IElementType> = setOf(
        T.STRING_START, T.STRING_TEXT, T.STRING_ESCAPE, T.STRING_END,
        T.STRING_INTERP_START, T.STRING_NAME_START, T.STRING_INTERP_END,
    )

    private val FORBIDDEN_START_TYPES = setOf(
        T.DOT, T.COMMA, T.COLON, T.SEMICOLON, T.RPAREN, T.RBRACKET, T.RBRACE,
        T.EQ, T.EQEQ, T.NEQ, T.LT, T.LE, T.GT, T.GE, T.AMP, T.AMPAMP, T.PIPE, T.PIPE_PIPE, T.CARET,
        T.STAR, T.SLASH, T.PERCENT, T.SHL, T.SHR,
        T.ARROW, T.FAT_ARROW, T.QUESTION, T.QQ, T.DOTDOT, T.DOTDOT_EQ,
        T.PLUS_EQ, T.MINUS_EQ, T.STAR_EQ, T.SLASH_EQ, T.PERCENT_EQ, T.AMP_EQ, T.PIPE_EQ,
        T.CARET_EQ, T.SHL_EQ, T.SHR_EQ,
        // A selection that starts inside a string literal is not a complete value.
        T.STRING_TEXT, T.STRING_ESCAPE, T.STRING_END, T.STRING_INTERP_START,
        T.STRING_NAME_START, T.STRING_INTERP_END,
    )

    private val FORBIDDEN_END_TYPES = setOf(
        T.DOT, T.COMMA, T.COLON, T.SEMICOLON, T.LPAREN, T.LBRACKET, T.LBRACE,
        T.CHAR, // harmless; explicit below covers operators
        T.EQ, T.EQEQ, T.NEQ, T.LT, T.LE, T.GT, T.GE, T.AMP, T.AMPAMP, T.PIPE, T.PIPE_PIPE, T.CARET,
        T.PLUS, T.MINUS, T.STAR, T.SLASH, T.PERCENT, T.SHL, T.SHR, T.TILDE, T.BANG,
        T.ARROW, T.FAT_ARROW, T.QUESTION, T.QQ, T.DOTDOT, T.DOTDOT_EQ,
        T.PLUS_EQ, T.MINUS_EQ, T.STAR_EQ, T.SLASH_EQ, T.PERCENT_EQ, T.AMP_EQ, T.PIPE_EQ,
        T.CARET_EQ, T.SHL_EQ, T.SHR_EQ,
        T.STRING_TEXT, T.STRING_ESCAPE, T.STRING_START, T.STRING_INTERP_START,
        T.STRING_NAME_START, T.STRING_INTERP_END,
    )

    private val CONTINUATION_PREV_TYPES = setOf(
        T.PLUS, T.MINUS, T.STAR, T.SLASH, T.PERCENT, T.AMP, T.AMPAMP, T.PIPE, T.PIPE_PIPE,
        T.CARET, T.SHL, T.SHR, T.EQEQ, T.NEQ, T.LT, T.LE, T.GT, T.GE, T.EQ,
        T.PLUS_EQ, T.MINUS_EQ, T.STAR_EQ, T.SLASH_EQ, T.PERCENT_EQ, T.AMP_EQ, T.PIPE_EQ,
        T.CARET_EQ, T.SHL_EQ, T.SHR_EQ, T.DOT, T.DOTDOT, T.DOTDOT_EQ, T.COMMA, T.COLON,
        T.ARROW, T.FAT_ARROW, T.QQ, T.QUESTION, T.TILDE, T.BANG,
    )

    private val CONTINUATION_NEXT_TYPES = setOf(
        T.DOT, T.QUESTION, T.QQ, T.DOTDOT, T.DOTDOT_EQ,
        T.PLUS, T.STAR, T.SLASH, T.PERCENT, T.AMP, T.AMPAMP, T.PIPE, T.PIPE_PIPE, T.CARET,
        T.SHL, T.SHR, T.EQEQ, T.NEQ, T.LT, T.LE, T.GT, T.GE, T.EQ,
        T.PLUS_EQ, T.MINUS_EQ, T.STAR_EQ, T.SLASH_EQ, T.PERCENT_EQ, T.AMP_EQ, T.PIPE_EQ,
        T.CARET_EQ, T.SHL_EQ, T.SHR_EQ,
    )

    private val END_FORBIDDEN_WORDS = setOf("as", "is", "in", "where", "catch", "else", "needs", "fails", "from")

    private val ASSIGN_TYPES = setOf(
        T.EQ, T.PLUS_EQ, T.MINUS_EQ, T.STAR_EQ, T.SLASH_EQ, T.PERCENT_EQ,
        T.AMP_EQ, T.PIPE_EQ, T.CARET_EQ, T.SHL_EQ, T.SHR_EQ,
    )

    private val CONTROL_TRANSFER_KEYWORDS = setOf("return", "break", "continue", "recur", "defer", "errdefer", "fail")

    fun prevRequiresContinuation(token: BloodToken): Boolean {
        if (token.type in CONTINUATION_PREV_TYPES) return true
        if (token.type === T.IDENTIFIER) return token.text in setOf("is", "as", "catch", "where")
        return false
    }

    fun nextIsContinuation(token: BloodToken): Boolean {
        if (token.type in CONTINUATION_NEXT_TYPES) return true
        if (token.type === T.IDENTIFIER) return token.text == "catch"
        if (token.type === T.KEYWORD) return token.text == "else"
        return false
    }

    fun isAssignmentOperator(type: IElementType): Boolean = type in ASSIGN_TYPES

    fun isControlTransferKeyword(text: String): Boolean = text in CONTROL_TRANSFER_KEYWORDS

    fun invalidStartReason(token: BloodToken): String? {
        if (token.type in FORBIDDEN_START_TYPES) return "it starts with `${token.text}`"
        if (token.type === T.KEYWORD && token.text in FORBIDDEN_START_KEYWORDS) {
            return "it starts with the keyword `${token.text}`"
        }
        return null
    }

    fun invalidEndReason(token: BloodToken): String? {
        if (token.type in FORBIDDEN_END_TYPES) return "it ends with the operator `${token.text}`"
        if (token.type === T.KEYWORD && token.text in FORBIDDEN_START_KEYWORDS) {
            return "it ends with the keyword `${token.text}`"
        }
        if (token.type === T.IDENTIFIER && token.text in END_FORBIDDEN_WORDS) {
            return "it ends with `${token.text}`"
        }
        return null
    }
}
