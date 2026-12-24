// Copyright 2026 Stanislav Yurin, AI Security Engineering LLC d/b/a Skanavi Labs
// SPDX-License-Identifier: Apache-2.0

package org.bloodlang.intellij.parser

import com.intellij.lang.ASTNode
import com.intellij.lang.ParserDefinition
import com.intellij.lang.PsiParser
import com.intellij.lexer.Lexer
import com.intellij.openapi.project.Project
import com.intellij.psi.FileViewProvider
import com.intellij.psi.PsiElement
import com.intellij.psi.PsiFile
import com.intellij.psi.tree.IFileElementType
import com.intellij.psi.tree.TokenSet
import org.bloodlang.intellij.BloodTypes as T
import org.bloodlang.intellij.psi.BloodFile
import org.bloodlang.intellij.psi.BloodPsiCreator

/** Wires the Blood lexer, parser, PSI file and token sets into the IntelliJ Platform. */
class BloodParserDefinition : ParserDefinition {

    override fun createLexer(project: Project): Lexer = BloodParsingLexer()

    override fun createParser(project: Project): PsiParser = BloodParser()

    override fun getFileNodeType(): IFileElementType = T.FILE

    override fun getWhitespaceTokens(): TokenSet = T.WHITESPACE_SET

    override fun getCommentTokens(): TokenSet = T.COMMENT_SET

    override fun getStringLiteralElements(): TokenSet = T.STRING_LITERAL_SET

    override fun createElement(node: ASTNode): PsiElement = BloodPsiCreator.createElement(node)

    override fun createFile(viewProvider: FileViewProvider): PsiFile = BloodFile(viewProvider)
}
