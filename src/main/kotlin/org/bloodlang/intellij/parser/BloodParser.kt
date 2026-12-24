// Copyright 2026 Stanislav Yurin, AI Security Engineering LLC d/b/a Skanavi Labs
// SPDX-License-Identifier: Apache-2.0

package org.bloodlang.intellij.parser

import com.intellij.lang.ASTNode
import com.intellij.lang.PsiBuilder
import com.intellij.lang.PsiParser
import com.intellij.psi.tree.IElementType

/**
 * Builds the PSI tree of a Blood file.
 *
 * The grammar follows the parser of Blood 0.0.21 and reports a syntax error
 * where the compiler refuses the source, but keeps going: a broken construct
 * ends at its own delimiters, its line, or the next declaration, and the rest
 * of the file is parsed as usual.
 *
 * It is a recursive-descent parser in layers, each in a file of its own:
 *
 *  * [BloodTokenCursor]: tokens, lookahead, errors and recovery
 *  * [BloodTypeParser]: types
 *  * [BloodLookahead]: telling apart readings of the same tokens
 *  * [BloodPatternParser]: patterns
 *  * [BloodExpressionParser]: operators, operands, literals and postfix chains
 *  * [BloodControlFlowParser]: blocks, closures and control flow
 *  * [BloodDeclarationParser]: declarations, signatures and the file
 */
class BloodParser : PsiParser {
    override fun parse(root: IElementType, builder: PsiBuilder): ASTNode {
        val file = builder.mark()
        BloodDeclarationParser(builder).parseFile()
        // Comments and whitespace after the last token belong to the file, too.
        while (!builder.eof()) builder.advanceLexer()
        file.done(root)
        return builder.treeBuilt
    }
}
