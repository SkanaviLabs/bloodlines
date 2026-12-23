package org.bloodlang.intellij.refactoring.extract

import com.intellij.openapi.util.TextRange
import com.intellij.psi.PsiElement
import com.intellij.psi.PsiFile
import com.intellij.psi.PsiNameIdentifierOwner
import com.intellij.psi.PsiNamedElement
import com.intellij.psi.tree.IElementType
import com.intellij.psi.util.PsiTreeUtil
import org.bloodlang.intellij.BloodTypes as T
import org.bloodlang.intellij.psi.BloodFile
import org.bloodlang.intellij.resolve.BloodFileModel
import org.bloodlang.intellij.resolve.BloodLocalBinding

/** Thrown internally when a selection cannot be refactored safely; the message is shown to the user. */
internal class BloodExtractionException(message: String) : RuntimeException(message)

internal data class BlockStatement(
    val block: PsiElement,
    val startOffset: Int,
    val endOffset: Int,
    val index: Int,
) {
    val text: String get() = block.containingFile.text.substring(startOffset, endOffset)
}

internal object BloodBlockStatements {

    private class Unit(
        val firstOffset: Int,
        val lastOffset: Int,
        val firstType: IElementType,
        val firstText: String,
        val lastType: IElementType,
        val lastText: String,
        val isLeaf: Boolean,
    )

    /**
     * Splits a `BLOCK` into its top-level statements using the same line-based
     * continuation rules the parser applies. Composite children (`LET_DECL`,
     * `IF_EXPR`, `BLOCK`, ...) are opaque units; raw parentheses/brackets are
     * tracked for nesting.
     */
    fun statements(block: PsiElement): List<BlockStatement> {
        val file = block.containingFile ?: return emptyList()
        val source = file.text
        val units = ArrayList<Unit>()
        var parenDepth = 0
        var bracketDepth = 0

        var child: PsiElement? = block.firstChild
        while (child != null) {
            if (!child.textRange.isEmpty) {
                if (child.firstChild == null) {
                    val type = child.node?.elementType
                    if (type == T.LBRACE || type == T.RBRACE) {
                        // The block's own braces are structural, not expression units.
                        if (type == T.LBRACE && child.textRange.startOffset <= block.textRange.startOffset) {
                            child = child.nextSibling
                            continue
                        }
                        if (type == T.RBRACE && child.textRange.endOffset >= block.textRange.endOffset) {
                            child = child.nextSibling
                            continue
                        }
                    }
                    if (!BloodRefactorText.isWhitespaceOrCommentLeaf(child)) {
                        val range = child.textRange
                        val token = BloodToken(type ?: T.BAD_CHARACTER, child.text, range.startOffset, range.endOffset, child)
                        units.add(Unit(range.startOffset, range.endOffset, token.type, token.text, token.type, token.text, true))
                    }
                } else {
                    val first = BloodRefactorText.firstCodeLeaf(child)
                    val last = BloodRefactorText.lastCodeLeaf(child)
                    if (first != null && last != null) {
                        val fr = first.textRange
                        val lr = last.textRange
                        units.add(
                            Unit(
                                child.textRange.startOffset,
                                child.textRange.endOffset,
                                first.node?.elementType ?: T.BAD_CHARACTER,
                                first.text,
                                last.node?.elementType ?: T.BAD_CHARACTER,
                                last.text,
                                false,
                            )
                        )
                    }
                }
            }
            child = child.nextSibling
        }
        if (units.isEmpty()) return emptyList()

        val result = ArrayList<BlockStatement>()
        var currentStartUnit = 0
        var currentStart = units[0].firstOffset
        for (i in 1 until units.size) {
            val prev = units[i - 1]
            val unit = units[i]
            val gap = source.subSequence(prev.lastOffset.coerceAtMost(source.length), unit.firstOffset.coerceAtMost(source.length))
            val newline = gap.indexOf('\n') >= 0 || gap.indexOf('\r') >= 0
            val prevToken = BloodToken(prev.lastType, prev.lastText, prev.lastOffset, prev.lastOffset, block)
            val nextToken = BloodToken(unit.firstType, unit.firstText, unit.firstOffset, unit.firstOffset, block)
            val atTopLevel = parenDepth == 0 && bracketDepth == 0
            val semicolonBoundary = prev.lastType === T.SEMICOLON && atTopLevel
            val lineBoundary = newline && atTopLevel &&
                !BloodTokenRules.prevRequiresContinuation(prevToken) &&
                !BloodTokenRules.nextIsContinuation(nextToken)
            if (semicolonBoundary || lineBoundary) {
                val stmtEnd = prev.lastOffset
                if (stmtEnd > currentStart) {
                    result.add(BlockStatement(block, currentStart, stmtEnd, result.size))
                }
                currentStart = unit.firstOffset
                currentStartUnit = i
            }
            // Update delimiter nesting after a raw leaf unit. Composite units
            // (LET_DECL, IF_EXPR, BLOCK, ...) are self-contained operands.
            if (unit.isLeaf) {
                when (unit.lastType) {
                    T.LPAREN -> parenDepth++
                    T.RPAREN -> if (parenDepth > 0) parenDepth--
                    T.LBRACKET -> bracketDepth++
                    T.RBRACKET -> if (bracketDepth > 0) bracketDepth--
                    else -> {}
                }
            }
        }
        val last = units.last()
        if (last.lastOffset > currentStart) {
            result.add(BlockStatement(block, currentStart, last.lastOffset, result.size))
        }
        if (currentStartUnit >= units.size) return result
        return result
    }

    fun statementContaining(statements: List<BlockStatement>, start: Int, end: Int): BlockStatement? {
        return statements.firstOrNull { start >= it.startOffset && end <= it.endOffset }
    }
}

internal data class FreeVariable(
    /** Source spelling of the declaration (keeps `r#` for raw identifiers). */
    val sourceName: String,
    val semanticName: String,
    val binding: BloodLocalBinding,
    val firstOffset: Int,
    val typeText: String?,
) {
    val bindingElement: PsiElement get() = binding.element
}

internal class ValidatedExpression(
    val file: PsiFile,
    val startOffset: Int,
    val endOffset: Int,
    val text: String,
    val tokens: List<BloodToken>,
    val block: PsiElement,
    val statement: BlockStatement,
    val freeVariables: List<FreeVariable>,
    val warnings: List<String>,
)

internal class ValidatedStatementSelection(
    val file: PsiFile,
    val startOffset: Int,
    val endOffset: Int,
    val text: String,
    val block: PsiElement,
    val statements: List<BlockStatement>,
    val trailingCommentEndOffset: Int,
)

internal object BloodSelectionAnalyzer {

    // ------------------------------------------------------------------
    // Selection normalisation and block lookup
    // ------------------------------------------------------------------

    fun normalizeSelection(file: PsiFile, rawSelection: TextRange): TextRange {
        val text = file.text
        if (rawSelection.startOffset == rawSelection.endOffset) {
            return BloodRefactorText.selectionForCaret(file, rawSelection.startOffset)
                ?: throw BloodExtractionException("Place the caret on an expression or select one to extract.")
        }
        val trimmed = BloodRefactorText.trimSelection(text, rawSelection.startOffset, rawSelection.endOffset)
            ?: throw BloodExtractionException("The selection is empty.")
        return trimmed
    }

    /**
     * Allows a selection to include the line comment trailing the last selected
     * token: such a comment is left in place instead of being moved.
     */
    fun clampTrailingComment(file: PsiFile, selection: TextRange): TextRange {
        val text = file.text
        var end = selection.endOffset
        // If selection ends inside or after a comment, find the comment token.
        val startLeaf = file.findElementAt(selection.startOffset) ?: return selection
        val probe = (end - 1).coerceAtLeast(selection.startOffset)
        val endLeaf = file.findElementAt(probe) ?: return selection
        if (BloodRefactorText.isCommentLeaf(endLeaf) && endLeaf.textRange.endOffset >= end && endLeaf.textRange.startOffset > selection.startOffset) {
            // The selection ran into a trailing comment on the same line as code.
            end = endLeaf.textRange.startOffset
            while (end > selection.startOffset && text[end - 1].isWhitespace() && text[end - 1] != '\n') end--
            if (end > selection.startOffset) {
                return TextRange(selection.startOffset, end)
            }
            return TextRange(selection.startOffset, endLeaf.textRange.startOffset)
        }
        if (startLeaf === endLeaf) return selection
        return selection
    }

    fun enclosingBlock(file: PsiFile, start: Int, end: Int): PsiElement? {
        val leaf = file.findElementAt(start) ?: return null
        var current: PsiElement? = leaf
        var best: PsiElement? = null
        while (current != null && current !is PsiFile) {
            if (current.node?.elementType === T.BLOCK) {
                val range = current.textRange
                if (range.startOffset <= start && range.endOffset >= end) {
                    if (best == null || range.length < best.textRange.length) best = current
                }
            }
            current = current.parent
        }
        return best
    }

    fun nestedControlReason(leaf: PsiElement, block: PsiElement): String? {
        var current: PsiElement? = leaf
        while (current != null && current !== block && current !is PsiFile) {
            val type = current.node?.elementType
            when (type) {
                T.CLOSURE -> return "Cannot extract from inside a closure body: the extracted value would be evaluated once instead of per closure invocation."
                T.MATCH_ARM, T.CATCH_ARM -> return "Cannot extract from inside a match/catch arm body: the expression is evaluated conditionally."
                T.WHILE_EXPR -> {
                    // The while body is a nested BLOCK and would have been chosen as the innermost block;
                    // reaching WHILE_EXPR here means the selection is in the condition header.
                    return "Cannot extract from a while condition: it is evaluated on every iteration."
                }
                else -> {}
            }
            current = current.parent
        }
        return null
    }

    private fun checkNoDeclarationOrPatternContext(
        file: PsiFile,
        start: Int,
        end: Int,
        tokens: List<BloodToken>,
    ) {
        for (token in tokens) {
            if (token.isComment) continue
            if (BloodRefactorText.isInsideDeclarationName(token.leaf, file)) {
                throw BloodExtractionException("The selection includes a declaration or binding name; select an expression or complete statements instead.")
            }
        }
        // A selection in the pattern/type portion of a `let` is not an expression.
        for (token in tokens) {
            if (token.isComment) continue
            var current: PsiElement? = token.leaf
            while (current != null && current !is PsiFile) {
                if (current.node?.elementType === T.LET_DECL) {
                    val eq = current.node?.findChildByType(T.EQ)
                    if (eq == null || token.startOffset < eq.startOffset) {
                        throw BloodExtractionException("The selection is inside a `let` binding pattern or type annotation; select the initializer expression instead.")
                    }
                    // A token before the EQ inside the let initializer's nested expression is fine.
                }
                if (current.node?.elementType === T.MATCH_ARM || current.node?.elementType === T.CATCH_ARM) {
                    val arrow = current.node?.findChildByType(T.FAT_ARROW)
                    if (arrow == null || token.startOffset < arrow.startOffset) {
                        throw BloodExtractionException("The selection is inside a pattern; select an expression or complete statements instead.")
                    }
                }
                current = current.parent
            }
        }
    }

    // ------------------------------------------------------------------
    // Expression selection
    // ------------------------------------------------------------------

    fun validateExpression(
        file: PsiFile,
        rawSelection: TextRange,
        allowTrailingComment: Boolean = true,
    ): ValidatedExpression {
        var selection = normalizeSelection(file, rawSelection)
        val source = file.text
        val rawTokensBeforeClamp = BloodRefactorText.tokensIn(file, selection.startOffset, selection.endOffset)
        // A trailing line comment may be excluded automatically when requested.
        if (allowTrailingComment && rawTokensBeforeClamp.isNotEmpty() && rawTokensBeforeClamp.last().isComment) {
            val lastComment = rawTokensBeforeClamp.last()
            if (lastComment.startOffset > selection.startOffset) {
                var end = lastComment.startOffset
                while (end > selection.startOffset && source[end - 1].isWhitespace()) end--
                if (end > selection.startOffset) {
                    selection = TextRange(selection.startOffset, end)
                }
            }
        }

        val startLeaf = file.findElementAt(selection.startOffset)
            ?: throw BloodExtractionException("The selection does not start on a Blood token.")
        if (BloodRefactorText.isCommentLeaf(startLeaf)) {
            throw BloodExtractionException("The selection starts with a comment; select only the expression.")
        }
        val endLeaf = file.findElementAt(selection.endOffset - 1)
            ?: throw BloodExtractionException("The selection does not end on a Blood token.")
        if (BloodRefactorText.isCommentLeaf(endLeaf)) {
            throw BloodExtractionException("The selection ends with a comment; select only the expression.")
        }
        if (selection.startOffset < startLeaf.textRange.startOffset || selection.startOffset > startLeaf.textRange.endOffset) {
            throw BloodExtractionException("The selection starts in the middle of a token; select a complete expression.")
        }
        if (selection.endOffset < endLeaf.textRange.startOffset || selection.endOffset > endLeaf.textRange.endOffset) {
            throw BloodExtractionException("The selection ends in the middle of a token; select a complete expression.")
        }
        if (startLeaf.textRange.startOffset < selection.startOffset && startLeaf.textRange.endOffset > selection.startOffset) {
            throw BloodExtractionException("The selection starts in the middle of a token (`${startLeaf.text}`); select a complete expression.")
        }
        if (endLeaf.textRange.startOffset < selection.endOffset && endLeaf.textRange.endOffset > selection.endOffset) {
            throw BloodExtractionException("The selection ends in the middle of a token (`${endLeaf.text}`); select a complete expression.")
        }

        val tokens = BloodRefactorText.tokensIn(file, selection.startOffset, selection.endOffset)
        if (tokens.isEmpty()) throw BloodExtractionException("The selection contains no expression.")
        if (tokens.any { it.isComment }) {
            throw BloodExtractionException("The selection includes a comment; select only the expression so the comment is preserved.")
        }
        // The range must cover exactly the selected tokens (no hidden partial tokens).
        if (tokens.first().startOffset != selection.startOffset || tokens.last().endOffset != selection.endOffset) {
            throw BloodExtractionException("The selection does not align with token boundaries; select a complete expression.")
        }

        val first = tokens.first()
        val last = tokens.last()
        BloodTokenRules.invalidStartReason(first)?.let {
            throw BloodExtractionException("The selection is not a complete expression: $it.")
        }
        BloodTokenRules.invalidEndReason(last)?.let {
            throw BloodExtractionException("The selection is not a complete expression: $it.")
        }

        validateBalancedAndSingleExpression(file, tokens, selection)

        // Context checks.
        val block = enclosingBlock(file, selection.startOffset, selection.endOffset)
            ?: throw BloodExtractionException("The selection is not inside a function or block body.")
        nestedControlReason(startLeaf, block)?.let { throw BloodExtractionException(it) }
        checkNoDeclarationOrPatternContext(file, selection.startOffset, selection.endOffset, tokens)

        val statements = BloodBlockStatements.statements(block)
        val statement = BloodBlockStatements.statementContaining(statements, selection.startOffset, selection.endOffset)
            ?: throw BloodExtractionException("The selection spans multiple statements; select an expression within one statement or extract a function from complete statements.")

        val freeVars = collectFreeVariables(file, selection.startOffset, selection.endOffset, forFunction = false)
        val expressionText = source.substring(selection.startOffset, selection.endOffset)
        return ValidatedExpression(
            file = file,
            startOffset = selection.startOffset,
            endOffset = selection.endOffset,
            text = expressionText,
            tokens = tokens,
            block = block,
            statement = statement,
            freeVariables = freeVars,
            warnings = emptyList(),
        )
    }

    private fun validateBalancedAndSingleExpression(file: PsiFile, tokens: List<BloodToken>, selection: TextRange) {
        val source = file.text
        val stack = ArrayList<IElementType>()
        fun openerFor(type: IElementType): IElementType? = when (type) {
            T.RPAREN -> T.LPAREN
            T.RBRACKET -> T.LBRACKET
            T.RBRACE -> T.LBRACE
            else -> null
        }
        fun isOpener(type: IElementType): Boolean = type === T.LPAREN || type === T.LBRACKET || type === T.LBRACE
        fun isCloser(type: IElementType): Boolean = type === T.RPAREN || type === T.RBRACKET || type === T.RBRACE

        var stringDepth = 0
        for (i in tokens.indices) {
            val token = tokens[i]
            // Structured string literals (`STRING_START` ... `STRING_END`, with holes)
            // are atomic values: their inner tokens are never statement syntax.
            if (stringDepth > 0 || token.type === T.STRING_START) {
                when (token.type) {
                    T.STRING_START -> stringDepth++
                    T.STRING_END -> if (stringDepth > 0) stringDepth--
                    else -> {}
                }
                continue
            }
            val depth = stack.size
            if (depth == 0) {
                when {
                    token.type === T.SEMICOLON -> throw BloodExtractionException(
                        "The selection spans more than one statement; select a single expression or complete statements for Extract Function."
                    )
                    token.type === T.COMMA -> throw BloodExtractionException(
                        "The selection contains a top-level comma (more than one expression); select a single expression."
                    )
                    token.type === T.COLON -> throw BloodExtractionException(
                        "The selection is not a single expression (it contains a top-level `:`)."
                    )
                    token.type === T.FAT_ARROW || token.type === T.ARROW -> throw BloodExtractionException(
                        "The selection is not a complete expression (unexpected `${token.text}`)."
                    )
                    token.type === T.KEYWORD && token.text in setOf(
                        "let", "return", "break", "continue", "recur", "else", "fn", "struct", "enum",
                        "const", "test", "while", "for", "region",
                    ) -> throw BloodExtractionException(
                        "The selection contains a statement keyword `${token.text}`; select a single expression."
                    )
                }
                if (token.type === T.CONTEXTUAL_KEYWORD) {
                    // Contextual keyword nodes are only possible at statement/expression heads.
                    val text = token.text
                    if (text in setOf("defer", "errdefer")) {
                        throw BloodExtractionException("The selection contains `${text}`, which cannot be moved into an extracted expression.")
                    }
                }
            }
            if (isOpener(token.type)) {
                stack.add(token.type)
            } else if (isCloser(token.type)) {
                val expected = openerFor(token.type)
                if (stack.isEmpty() || stack.last() !== expected) {
                    throw BloodExtractionException("The selection has an unmatched `${token.text}`; select a complete expression.")
                }
                stack.removeAt(stack.size - 1)
            }
            // Newline separation between top-level tokens: reject unrelated statements.
            if (i > 0) {
                val prev = tokens[i - 1]
                if (depth == 0) {
                    val gap = source.subSequence(prev.endOffset.coerceAtMost(source.length), token.startOffset.coerceAtMost(source.length))
                    if (gap.indexOf('\n') >= 0 || gap.indexOf('\r') >= 0) {
                        if (!BloodTokenRules.prevRequiresContinuation(prev) && !BloodTokenRules.nextIsContinuation(token)) {
                            throw BloodExtractionException(
                                "The selection spans multiple lines that are not a single continued expression; select one statement or expression."
                            )
                        }
                    }
                }
            }
        }
        if (stringDepth != 0) {
            throw BloodExtractionException("The selection contains an unterminated string literal; select a complete expression.")
        }
        if (stack.isNotEmpty()) {
            val open = when (stack.last()) {
                T.LPAREN -> "("
                T.LBRACKET -> "["
                else -> "{"
            }
            throw BloodExtractionException("The selection has an unclosed `$open`; select a complete expression.")
        }

        val first = tokens.first()
        val last = tokens.last()
        val prevOutside = BloodRefactorText.prevSignificantLeaf(first.leaf)
        if (prevOutside != null) {
            val prevType = prevOutside.node?.elementType
            val prevText = prevOutside.text
            if (prevType === T.DOT) {
                throw BloodExtractionException("The selection starts at the member part of a member access; select the whole expression (for example `value.member`).")
            }
            if (prevType === T.IDENTIFIER && prevText in setOf("as", "is", "in", "where")) {
                throw BloodExtractionException("The selection is in a type or pattern position after `$prevText`; select a value expression instead.")
            }
            if (prevType === T.DOTDOT || prevType === T.DOTDOT_EQ) {
                throw BloodExtractionException("The selection is one endpoint of a range; select the whole range expression.")
            }
        }
        val nextOutside = BloodRefactorText.nextSignificantLeaf(last.leaf)
        if (nextOutside != null) {
            val nextType = nextOutside.node?.elementType
            val nextStart = nextOutside.textRange.startOffset
            val directlyAdjacent = nextStart == last.endOffset
            if (directlyAdjacent && (nextType === T.LPAREN || nextType === T.LT)) {
                throw BloodExtractionException("The selection is only the callee of a call; select the whole call expression.")
            }
            if (nextType === T.DOTDOT || nextType === T.DOTDOT_EQ) {
                throw BloodExtractionException("The selection is one endpoint of a range; select the whole range expression.")
            }
            if (nextType === T.COLON) {
                throw BloodExtractionException("The selection is followed by `:`; it is not a complete expression.")
            }
        }
    }

    // ------------------------------------------------------------------
    // Statement selection
    // ------------------------------------------------------------------

    fun validateStatements(
        file: PsiFile,
        rawSelection: TextRange,
    ): ValidatedStatementSelection {
        val selection = normalizeSelection(file, rawSelection)
        val source = file.text
        val startLeaf = file.findElementAt(selection.startOffset)
            ?: throw BloodExtractionException("The selection does not start on a Blood token.")
        val endLeaf = file.findElementAt(selection.endOffset - 1)
            ?: throw BloodExtractionException("The selection does not end on a Blood token.")
        if (BloodRefactorText.isCommentLeaf(startLeaf)) {
            throw BloodExtractionException("The selection starts with a comment; select complete code statements.")
        }
        if (BloodRefactorText.isCommentLeaf(endLeaf)) {
            // Clamp a trailing line comment so it stays in place.
            var end = endLeaf.textRange.startOffset
            while (end > selection.startOffset && source[end - 1].isWhitespace()) end--
            if (end > selection.startOffset) {
                return validateStatements(file, TextRange(selection.startOffset, end))
            }
            throw BloodExtractionException("The selection contains only a comment.")
        }
        if (startLeaf.textRange.endOffset > selection.startOffset && startLeaf.textRange.startOffset < selection.startOffset) {
            throw BloodExtractionException("The selection starts in the middle of a token; select complete statements.")
        }
        if (endLeaf.textRange.endOffset > selection.endOffset && endLeaf.textRange.startOffset < selection.endOffset) {
            throw BloodExtractionException("The selection ends in the middle of a token; select complete statements.")
        }
        val block = enclosingBlock(file, selection.startOffset, selection.endOffset)
            ?: throw BloodExtractionException("The selection is not inside a function or block body.")
        // The selection may not cross a block boundary.
        val blockRange = block.textRange
        if (selection.startOffset < blockRange.startOffset || selection.endOffset > blockRange.endOffset) {
            throw BloodExtractionException("The selection crosses a block boundary; select complete statements in one block.")
        }
        val statements = BloodBlockStatements.statements(block)
        val containing = statements.filter { it.endOffset > selection.startOffset && it.startOffset < selection.endOffset }
        if (containing.isEmpty()) {
            throw BloodExtractionException("The selection does not cover any statements.")
        }
        val first = containing.first()
        val last = containing.last()
        if (selection.startOffset != first.startOffset) {
            throw BloodExtractionException(
                "Select complete statements: the selection starts inside `${BloodRefactorText.snippet(source, first.startOffset, first.endOffset)}`."
            )
        }
        if (selection.endOffset != last.endOffset) {
            throw BloodExtractionException(
                "Select complete statements: the selection ends inside `${BloodRefactorText.snippet(source, last.startOffset, last.endOffset)}`."
            )
        }
        return ValidatedStatementSelection(
            file = file,
            startOffset = selection.startOffset,
            endOffset = selection.endOffset,
            text = source.substring(selection.startOffset, selection.endOffset),
            block = block,
            statements = containing,
            trailingCommentEndOffset = selection.endOffset,
        )
    }

    // ------------------------------------------------------------------
    // Free variables / captures
    // ------------------------------------------------------------------

    fun collectFreeVariables(
        file: PsiFile,
        start: Int,
        end: Int,
        forFunction: Boolean,
    ): List<FreeVariable> {
        val bloodFile = file as? BloodFile ?: return emptyList()
        val model = BloodFileModel.get(bloodFile)
        val tokens = BloodRefactorText.tokensIn(file, start, end)
        val result = LinkedHashMap<String, FreeVariable>()

        fun addOccurrence(name: String, offset: Int, sourceLeaf: PsiElement? = null) {
            val binding = model.resolveLocal(name, offset) ?: return
            if (binding.kind === T.TYPE_PARAM || binding.element.node?.elementType === T.TYPE_PARAM) {
                if (forFunction) {
                    throw BloodExtractionException(
                        "The selection references the type parameter `${binding.name}`; extracting a generic helper function is not supported. Select code that does not use type parameters."
                    )
                }
                return
            }
            val declRange = binding.element.textRange
            val declaredInside = declRange.startOffset >= start && declRange.endOffset <= end
            if (declaredInside) return
            val existing = result[name]
            if (existing != null) {
                if (existing.bindingElement !== binding.element) {
                    throw BloodExtractionException(
                        "The selection references two different bindings named `$name`; split the extraction or rename one binding first."
                    )
                }
                return
            }
            val sourceName = binding.element.let { element ->
                val identifier = (element as? PsiNameIdentifierOwner)?.nameIdentifier
                val identifierText = if (identifier != null) {
                    if (identifier.firstChild == null) identifier.text else BloodRefactorText.firstCodeLeaf(identifier)?.text
                } else {
                    null
                }
                identifierText?.takeIf { BloodRefactorText.semanticName(it) == name } ?: name
            }
            val typeText = declaredTypeText(binding.element)
            result[name] = FreeVariable(sourceName, name, binding, offset, typeText)
        }

        for (token in tokens) {
            if (token.isComment) continue
            when (token.type) {
                T.STRING, T.BLOCK_STRING -> {
                    for ((name, absoluteOffset) in interpolationReferences(token)) {
                        addOccurrence(name, absoluteOffset)
                    }
                }
                T.IDENTIFIER -> {
                    val semantic = token.semanticText
                    val raw = token.text.startsWith("r#")
                    if (!raw && token.text in T.HARD_KEYWORDS) continue
                    if (raw && semantic == "_") continue
                    val leaf = token.leaf
                    if (BloodRefactorText.isInsideDeclarationName(leaf, file)) continue
                    if (BloodRefactorText.isInsideContextualKeyword(leaf)) continue
                    // Labels (`field: value`) and member names (`value.field`) are not free variables.
                    val prev = BloodRefactorText.prevSignificantLeaf(leaf)
                    if (prev != null && prev.node?.elementType === T.DOT) continue
                    val next = BloodRefactorText.nextSignificantLeaf(leaf)
                    if (next != null && next.node?.elementType === T.COLON) continue
                    addOccurrence(semantic, token.startOffset)
                }
                else -> {}
            }
        }
        return result.values.toList()
    }

    /**
     * Finds `$name` and `${expr}` interpolation references inside ordinary and
     * block string tokens. Raw, byte and C strings do not interpolate.
     */
    fun interpolationReferences(token: BloodToken): List<Pair<String, Int>> {
        if (token.type !== T.STRING && token.type !== T.BLOCK_STRING) return emptyList()
        val text = token.text
        val out = ArrayList<Pair<String, Int>>()
        var i = 0
        while (i < text.length) {
            val c = text[i]
            if (c != '$') {
                i++
                continue
            }
            if (i + 1 < text.length && text[i + 1] == '$') {
                i += 2
                continue
            }
            if (i + 1 >= text.length) break
            val next = text[i + 1]
            if (next == '{') {
                var depth = 1
                var j = i + 2
                while (j < text.length && depth > 0) {
                    when (text[j]) {
                        '{' -> depth++
                        '}' -> depth--
                        else -> {}
                    }
                    j++
                }
                val contentStart = i + 2
                val contentEnd = if (depth == 0) j - 1 else text.length
                val content = text.substring(contentStart, contentEnd.coerceAtLeast(contentStart))
                var o = 0
                while (o < content.length) {
                    val ch = content[o]
                    if (ch == 'r' && o + 1 < content.length && content[o + 1] == '#') {
                        o += 2
                        continue
                    }
                    if (ch.isLetter() || ch == '_') {
                        val identStart = o
                        o++
                        while (o < content.length && (content[o].isLetterOrDigit() || content[o] == '_')) o++
                        val name = content.substring(identStart, o)
                        val prevChar = if (identStart > 0) content[identStart - 1] else '\u0000'
                        if (prevChar == '.' || name in T.HARD_KEYWORDS) continue
                        val absolute = token.startOffset + contentStart + identStart
                        out.add(name to absolute)
                    } else {
                        o++
                    }
                }
                i = j
            } else if (next.isLetter() || next == '_') {
                var j = i + 1
                while (j < text.length && (text[j].isLetterOrDigit() || text[j] == '_')) j++
                val name = text.substring(i + 1, j)
                if (name !in T.HARD_KEYWORDS) {
                    out.add(name to (token.startOffset + i + 1))
                }
                i = j
            } else {
                i++
            }
        }
        return out
    }

    fun declaredTypeText(element: PsiElement): String? {
        val source = element.containingFile?.text ?: return null
        val type = element.node?.elementType
        if (type === T.PARAM) {
            val colon = element.node?.findChildByType(T.COLON) ?: return null
            val start = colon.startOffset + colon.textLength
            val end = element.textRange.endOffset
            return trimTypeText(source, start, end)
        }
        if (type === T.FIELD_DECL || type === T.CONST_DECL) {
            val colon = element.node?.findChildByType(T.COLON) ?: return null
            val eq = element.node?.findChildByType(T.EQ)
            val start = colon.startOffset + colon.textLength
            val end = if (eq != null && eq.startOffset > start) eq.startOffset else element.textRange.endOffset
            return trimTypeText(source, start, end)
        }
        // Locals (binders) take their annotation from the `let` statement whose
        // pattern declares them (not from an unrelated enclosing `let` initializer).
        var current: PsiElement? = element
        while (current != null && current !is PsiFile) {
            when (current.node?.elementType) {
                T.LET_DECL -> {
                    val letNode = current.node ?: return null
                    val eq = letNode.findChildByType(T.EQ)
                    // Only a binder in the pattern position owns the let's annotation.
                    if (eq != null && element.textRange.endOffset > eq.startOffset) return null
                    val colon = letNode.findChildByType(T.COLON) ?: return null
                    val start = colon.startOffset + colon.textLength
                    val end = if (eq != null && eq.startOffset > start) eq.startOffset else current.textRange.endOffset
                    return trimTypeText(source, start, end)
                }
                T.MATCH_ARM, T.CATCH_ARM, T.CLOSURE, T.FOR_EXPR, T.LOOP_EXPR, T.IF_EXPR, T.WHILE_EXPR -> return null
                T.PARAM -> if (element !== current) return null else return declaredTypeText(current)
                else -> {}
            }
            current = current.parent
        }
        return null
    }

    private fun trimTypeText(source: String, start: Int, end: Int): String? {
        if (start < 0 || end > source.length || start >= end) return null
        val text = source.substring(start, end).trim()
        return text.takeIf { it.isNotEmpty() }
    }
}
