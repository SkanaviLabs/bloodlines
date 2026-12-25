// Copyright 2026 Stanislav Yurin, AI Security Engineering LLC d/b/a Skanavi
// SPDX-License-Identifier: Apache-2.0

package org.bloodlang.intellij.refactoring.extract

import com.intellij.openapi.application.ReadAction
import com.intellij.openapi.project.Project
import com.intellij.openapi.util.TextRange
import com.intellij.psi.PsiElement
import com.intellij.psi.PsiFile
import com.intellij.psi.util.PsiTreeUtil
import org.bloodlang.intellij.BloodTypes as T
import org.bloodlang.intellij.psi.BloodFile
import org.bloodlang.intellij.psi.BloodNamedElementImpl
import org.bloodlang.intellij.refactoring.extract.BloodExpressions.Companion.children
import org.bloodlang.intellij.refactoring.extract.BloodExpressions.Companion.isExpression
import org.bloodlang.intellij.resolve.BloodProjectIndex

enum class ExtractFunctionMode { EXPRESSION, STATEMENTS }

data class ExtractedParameter(
    /** Spelling used in the generated signature (keeps `r#` for raw identifiers). */
    val name: String,
    val typeText: String,
)

/** Result of a headless Extract Function invocation. */
sealed class ExtractFunctionResult {
    data class Success(
        val name: String,
        /** Name as declared/called (for companions this includes the owner prefix, e.g. `Line.helper`). */
        val qualifiedName: String,
        val functionText: String,
        val callText: String,
        val parameters: List<ExtractedParameter>,
        /** Null when the function returns `()`. */
        val returnType: String?,
        val mode: ExtractFunctionMode,
        /** Original document range replaced by the call. */
        val replacedRange: TextRange,
        /** Offset in the original document where the generated function was inserted. */
        val insertedOffset: Int,
        val warnings: List<String>,
        /** Offset of the new function's name in the edited document. */
        val nameOffset: Int,
    ) : ExtractFunctionResult()

    data class Failure(val message: String) : ExtractFunctionResult()
}

/**
 * Headless, test-friendly Extract Function refactoring for Blood.
 *
 * * An expression selection is replaced by a call and the expression becomes
 *   the body of the new function. Local variables it reads become parameters.
 * * A selection of complete statements becomes a new function containing those
 *   statements. If one selected `let` binding is used after the selection, the
 *   function returns it and the selection is replaced by `let name = call(...)`.
 * * Inside a companion declaration (`fn Line.price(l: Line)`) the helper is
 *   generated as a companion of the same owner (`fn Line.helper(...)`) and
 *   called as `Line.helper(...)`; otherwise a top-level `fn` is generated after
 *   the enclosing top-level item in the same namespace.
 *
 * Blood requires every parameter and result type in a signature, and passes
 * parameters as read borrows. Selections with a type that cannot be determined
 * and selections that modify or consume a captured local are therefore refused,
 * as are control-flow escapes, implicit `self`, type parameters and more than
 * one escaping binding. Failures and services become `fails` and `needs` rows.
 */
class BloodExtractFunctionProcessor(private val project: Project) {

    fun extractFunction(file: PsiFile, selection: TextRange, name: String? = null): ExtractFunctionResult {
        if (file !is BloodFile) return ExtractFunctionResult.Failure("Extract Function is only available for Blood files.")
        BloodRefactorText.commit(file)
        val plan = try {
            ReadAction.computeBlocking<Plan, RuntimeException> { FunctionExtraction(project, file).plan(selection, name) }
        } catch (e: BloodExtractionException) {
            return ExtractFunctionResult.Failure(e.message!!)
        }
        BloodRefactorText.applyEdits(project, "Extract Function", file, plan.source, plan.edits)?.let {
            return ExtractFunctionResult.Failure(it)
        }
        return plan.result
    }

    fun canExtract(file: PsiFile, selection: TextRange): Boolean = suggestName(file, selection) != null

    /** Returns the function name [extractFunction] would choose, or null. */
    fun suggestName(file: PsiFile, selection: TextRange): String? {
        if (file !is BloodFile) return null
        return try {
            ReadAction.computeBlocking<String, RuntimeException> { FunctionExtraction(project, file).plan(selection, null).result.name }
        } catch (_: BloodExtractionException) {
            null
        }
    }
}

private class Plan(val source: String, val edits: List<BloodTextEdit>, val result: ExtractFunctionResult.Success)

private fun refuse(message: String): Nothing = throw BloodExtractionException(message)

/** Plans one extraction in [file]; must be used inside a read action. */
private class FunctionExtraction(private val project: Project, private val file: BloodFile) {

    private val source: String = file.text
    private val expressions = BloodExpressions(file)
    private val analyzer = BloodSelectionAnalyzer(file, expressions)
    private val warnings = ArrayList<String>()

    /** `let` statements that move into the new function and so own their value there. */
    private val movedLets = HashSet<PsiElement>()

    fun plan(rawSelection: TextRange, requestedName: String?): Plan {
        val selection = analyzer.normalizeSelection(rawSelection)
        val statements = analyzer.statementsCovering(selection)
        return if (statements != null) planStatements(statements, requestedName) else planExpression(selection, requestedName)
    }

    // ------------------------------------------------------------------
    // Expression mode
    // ------------------------------------------------------------------

    private fun planExpression(selection: TextRange, requestedName: String?): Plan {
        val validated = analyzer.validateExpression(selection)
        val node = validated.node
        val signature = signature(listOf(node), validated.freeVariables, selection)
        val returnType = resultType(node)
        val target = target(node, requestedName)
        val call = "${target.qualifiedName}(${signature.arguments})${signature.propagation}"
        return finish(
            target, signature, returnType,
            body = "    ${validated.text}",
            call = call,
            replacement = BloodExpressions.replacement(node, call),
            mode = ExtractFunctionMode.EXPRESSION,
            selection = selection,
        )
    }

    // ------------------------------------------------------------------
    // Statement mode
    // ------------------------------------------------------------------

    private fun planStatements(selected: ValidatedStatementSelection, requestedName: String?): Plan {
        val selection = TextRange(selected.startOffset, selected.endOffset)
        val nodes = selected.statements.map { it.node }
        rejectPatternLets(nodes)
        val signature = signature(nodes, analyzer.freeVariables(selection), selection)
        val target = target(nodes.first(), requestedName)
        val call = "${target.qualifiedName}(${signature.arguments})${signature.propagation}"

        val escaping = escapingBinding(selected)
        val last = nodes.last()
        val isTail = BloodBlockStatements.statements(selected.block).last().node === last
        val body = StringBuilder(statementBody(selection))
        val returnType: String?
        var replacement = call
        if (escaping != null) {
            val declared = BloodSignatures.declaredType(escaping)
            val initializer = initializerOf(escaping.parent)
            if (initializer == null || borrowsFromElsewhere(initializer)) {
                refuse("`${escaping.semanticName}` is used after the selection but borrows its value, so the new function cannot return it.")
            }
            returnType = declared ?: expressions.render(expressions.typeOf(initializer), selected.startOffset)
                ?: refuse("The type of `${escaping.semanticName}`, which the new function has to return, could not be determined; annotate its `let` first.")
            rejectBorrowedType(returnType)
            val sourceName = escaping.nameIdentifier!!.text
            replacement = "let $sourceName${declared?.let { ": $it" } ?: ""} = $call"
            body.append("\n    ").append(sourceName)
        } else if (isTail) {
            returnType = if (producesUnit(last)) null else resultType(last)
        } else {
            returnType = null
            // The last expression would become the function's result even with a `;` after it.
            if (!producesUnit(last)) body.append("\n    ()")
        }
        if (source[selection.endOffset - 1] == ';') replacement += ";"
        return finish(
            target, signature, returnType,
            body = body.toString(),
            call = call,
            replacement = BloodTextEdit(selection, replacement),
            mode = ExtractFunctionMode.STATEMENTS,
            selection = selection,
        )
    }

    /** Destructuring and `let ... else` statements are refused so their binders cannot silently escape. */
    private fun rejectPatternLets(nodes: List<PsiElement>) {
        for (let in descendants(nodes).filter { it.node.elementType === T.LET_DECL }) {
            val parts = children(let)
            if (parts.any { BloodExpressions.isKeyword(it, "else") }) {
                refuse("The selected `let ... else` statement cannot be extracted: its `else` branch would move into the helper.")
            }
            if (parts.getOrNull(1)?.node?.elementType !== T.BINDER || parts.getOrNull(2)?.node?.elementType !in setOf(T.COLON, T.EQ)) {
                refuse(
                    "The selection contains a destructuring or pattern `let` binding; " +
                        "extract a simpler statement range so the bindings stay in the enclosing block.",
                )
            }
        }
    }

    /** The one selected `let` binding that code after the selection still uses. */
    private fun escapingBinding(selected: ValidatedStatementSelection): BloodNamedElementImpl? {
        val declared = selected.statements.map { it.node }.filter { it.node.elementType === T.LET_DECL }
            .mapNotNull { children(it).getOrNull(1) as? BloodNamedElementImpl }
        if (declared.isEmpty()) return null
        val used = BloodExpressions.references(selected.block)
            .filter { it.textRange.startOffset >= selected.endOffset }
            .mapTo(HashSet()) { it.reference.resolve() }
        val escaping = declared.filter { it in used }
        if (escaping.size > 1) {
            refuse(
                "The selected statements define ${escaping.joinToString(", ") { "`${it.semanticName}`" }}, which are all used after " +
                    "the selection. Extract a smaller selection so at most one variable has to be returned.",
            )
        }
        return escaping.singleOrNull()
    }

    private fun initializerOf(let: PsiElement): PsiElement? =
        children(let).dropWhile { it.node.elementType !== T.EQ }.firstOrNull { isExpression(it) }

    /** Selected text with its first line's indentation replaced by one level, except around multi-line strings. */
    private fun statementBody(selection: TextRange): String {
        val text = selection.substring(source)
        val multiLineToken = BloodRefactorText.tokensIn(file, selection.startOffset, selection.endOffset).any { it.text.contains('\n') }
        if (multiLineToken) return "    $text"
        val indent = BloodRefactorText.leadingIndentOfLine(source, selection.startOffset)
        return text.split('\n').joinToString("\n") { line ->
            val dedented = line.removePrefix(indent)
            if (dedented.isEmpty()) dedented else "    $dedented"
        }
    }

    // ------------------------------------------------------------------
    // Result type
    // ------------------------------------------------------------------

    /** Text of the type of [expression], or null for `()`; refuses when it is unknown or borrowed. */
    private fun resultType(expression: PsiElement): String? {
        val callable = BloodExpressions.enclosingCallable(expression) as? BloodNamedElementImpl
        val isFunctionTail = expression.parent.parent === callable && BloodBlockStatements.statements(expression.parent).last().node === expression
        if (borrowsFromElsewhere(expression)) {
            refuse(
                "The value of the selection borrows from a local or parameter; the new function could not return it. " +
                    "Select a larger expression, or `.clone()` the value.",
            )
        }
        if (isFunctionTail) {
            val declared = callable.returnTypeText ?: return null
            rejectBorrowedType(declared)
            return declared.takeIf { it != "()" }
        }
        val offset = expression.textRange.startOffset
        val type = expressions.render(expressions.typeOf(expression), offset)
            ?: expressions.render(expressions.expectedType(expression), offset)
            ?: refuse(
                "The type of the selection could not be determined, and Blood requires a result type in the signature; " +
                    "bind the value with an annotated `let` first.",
            )
        rejectBorrowedType(type)
        return type.takeIf { it != "()" }
    }

    private fun rejectBorrowedType(type: String) {
        if (isBorrowedType(type)) refuse("The new function would have to return a borrowed value (`$type`); extract the code that uses it instead.")
    }

    private fun isBorrowedType(type: String): Boolean = BORROWED_WORD.containsMatchIn(type) || SLICE.containsMatchIn(type)

    /** True when a result of [expression] is owned by something the new function only borrows. */
    private fun borrowsFromElsewhere(expression: PsiElement): Boolean {
        val operands = children(expression).filter { isExpression(it) }
        return when (expression.node.elementType) {
            T.PAREN_EXPR -> operands.any { borrowsFromElsewhere(it) }
            T.BLOCK -> BloodBlockStatements.statements(expression).lastOrNull()?.let { isExpression(it.node) && borrowsFromElsewhere(it.node) } ?: false
            T.IF_EXPR -> operands.drop(1).any { borrowsFromElsewhere(it) }
            T.MATCH_EXPR -> children(expression).filter { it.node.elementType === T.MATCH_ARM }
                .any { arm -> children(arm).lastOrNull()?.let { isExpression(it) && borrowsFromElsewhere(it) } ?: false }
            T.TUPLE_EXPR, T.LIST_EXPR -> operands.any { borrowsFromElsewhere(it) }
            T.BINARY_EXPR -> BloodExpressions.operator(expression) === T.QQ && operands.any { borrowsFromElsewhere(it) }
            T.PROPAGATE_EXPR -> operands.any { borrowsFromElsewhere(it) }
            T.CALL_EXPR -> {
                val declaration = expressions.calleeDeclaration(expression)
                if (declaration != null) {
                    declaration.returnTypeText?.let { isBorrowedType(it) } ?: false
                } else {
                    expressions.calleeReference(expression)?.identifierText?.contains("view") ?: false
                }
            }
            else -> {
                if (!expressions.isPlace(expression) || expressions.isCopy(expressions.typeOf(expression))) return false
                val local = BloodExpressions.references(expression).first().reference.resolve() ?: return true
                val let = local.parent?.takeIf { it.node.elementType === T.LET_DECL }
                val initializer = let?.let { initializerOf(it) }
                // A local of the new function itself can be moved out, unless it is a borrow too.
                val isOwnLocal = initializer != null && let in movedLets
                !isOwnLocal || borrowsFromElsewhere(initializer)
            }
        }
    }

    private fun producesUnit(statement: PsiElement): Boolean = when (statement.node.elementType) {
        T.LET_DECL, T.ASSIGN_EXPR, T.WHILE_EXPR, T.ASSERT_EXPR, T.DEFER_EXPR, T.ERRDEFER_EXPR -> true
        T.FOR_EXPR, T.IF_EXPR -> children(statement).none { BloodExpressions.isKeyword(it, "else") }
        T.CALL_EXPR -> expressions.calleeDeclaration(statement)
            ?.let { it.kind in setOf(T.FN_DECL, T.OP_DECL) && it.returnTypeText == null } ?: false
        T.PROPAGATE_EXPR -> children(statement).firstOrNull()?.let { it.node.elementType === T.CALL_EXPR && producesUnit(it) } ?: false
        else -> false
    }

    // ------------------------------------------------------------------
    // Signature
    // ------------------------------------------------------------------

    private class Signature(val parameters: List<ExtractedParameter>, val needs: String?, val fails: String?) {
        val arguments: String get() = parameters.joinToString(", ") { it.name }
        val propagation: String get() = if (fails != null) "?" else ""
    }

    private fun signature(nodes: List<PsiElement>, captured: List<FreeVariable>, selection: TextRange): Signature {
        rejectUnmovableCode(nodes, selection)
        descendants(nodes).filterTo(movedLets) { it.node.elementType === T.LET_DECL }
        val parameters = captured.map { free ->
            if (free.binding.kind === T.TYPE_PARAM) {
                refuse("The selection references the type parameter `${free.semanticName}`; extracting a generic helper function is not supported.")
            }
            rejectModification(free)
            val type = BloodSignatures.declaredType(free.bindingElement)
                ?: expressions.render(expressions.bindingType(free.bindingElement), selection.startOffset)
                ?: refuse("The type of `${free.semanticName}` could not be determined, and Blood requires it in the signature; annotate its declaration first.")
            rejectMove(free)
            ExtractedParameter(free.sourceName, type)
        }
        return Signature(parameters, needsRow(nodes), failsRow(nodes))
    }

    private fun rejectModification(free: FreeVariable) {
        if (free.references.none { expressions.placeUse(it).mode === BloodAccessMode.MUT }) return
        refuse(
            "The selection modifies `${free.semanticName}`, which is declared outside the selection; the new function would get a " +
                "read-only borrow of it. Include the declaration or extract an expression instead.",
        )
    }

    private fun rejectMove(free: FreeVariable) {
        val name = free.semanticName
        for (reference in free.references) {
            val use = expressions.placeUse(reference)
            if (use.isMarkedMove) refuse("The selection moves `$name`, which is declared outside the selection; a parameter is only borrowed.")
            if (use.mode === BloodAccessMode.READ) continue
            val type = when {
                use.isReceiver -> use.receiverType
                // A shorthand field or `$name` hole is a bare name without an expression node.
                use.place === reference -> expressions.bindingType(free.bindingElement)
                else -> use.place?.let { expressions.typeOf(it) }
            }
            if (expressions.isCopy(type)) continue
            refuse(
                if (use.isReceiver) {
                    "A method called on `$name` may modify or consume it, and `$name` would only be borrowed by the new function."
                } else {
                    "The selection may take ownership of `$name` or part of it, but the new function would only borrow it. " +
                        "Clone the value or include the declaration in the selection."
                },
            )
        }
    }

    /** The `needs` row of the enclosing callable, when the selection may use a service. */
    private fun needsRow(nodes: List<PsiElement>): String? {
        val calls = descendants(nodes).filter { it.node.elementType === T.CALL_EXPR && mayNeedService(it) }
        val first = calls.firstOrNull() ?: return null
        val callable = BloodExpressions.enclosingCallable(first)
        val provided = generateSequence(nodes.first().parent) { it.parent }.takeWhile { it !== callable && it !is PsiFile }
            .any { it.node.elementType === T.PROVIDE_EXPR }
        if (provided) {
            refuse(
                "`${snippet(first)}` may use a service from the surrounding `provide` block; the new function would need a `needs` row " +
                    "that cannot be determined.",
            )
        }
        return callable?.let { BloodSignatures.clause(it, "needs") }
            ?: (callable as? BloodNamedElementImpl)?.memberOwner?.let { BloodSignatures.clause(it, "needs") }
    }

    private fun mayNeedService(call: PsiElement): Boolean {
        val declaration = expressions.calleeDeclaration(call)
        if (declaration != null) {
            return declaration.memberOwnerKind === T.SERVICE_DECL || BloodSignatures.clause(declaration, "needs") != null
        }
        return expressions.mayHaveSideEffects(call)
    }

    /** `fails { .. }` for the failures the selection passes on with `?`. */
    private fun failsRow(nodes: List<PsiElement>): String? {
        val propagations = ArrayList<PsiElement>()
        var rethrows = false
        fun visit(element: PsiElement) {
            when (element.node.elementType) {
                T.TRY_EXPR, T.CATCH_EXPR -> {
                    // Failures of the operand are handled here; only `=> ?` arms pass them on.
                    if (RETHROW_ARM.containsMatchIn(element.text)) rethrows = true
                    PsiTreeUtil.collectElements(element) { it.node.elementType === T.CATCH_ARM }.forEach { arm -> children(arm).forEach { visit(it) } }
                    return
                }
                T.PROPAGATE_EXPR -> propagations.add(element)
                T.CALL_EXPR -> rejectUnmarkedFailure(element)
            }
            children(element).forEach { visit(it) }
        }
        nodes.forEach { visit(it) }
        if (propagations.isEmpty() && !rethrows) return null

        val names = LinkedHashSet<String>()
        var known = !rethrows
        for (propagation in propagations) {
            val operand = children(propagation).first()
            val declaration = if (operand.node.elementType === T.CALL_EXPR) expressions.calleeDeclaration(operand) else null
            val types = declaration?.let {
                expressions.session.members.failsTypesOf(it, it.containingFile as BloodFile, emptyMap(), null)
            }.orEmpty()
            if (types.isEmpty()) {
                val type = expressions.typeOf(operand)
                if (type != null && expressions.isOptionOrResult(type)) {
                    refuse("`${snippet(propagation)}` returns early from the enclosing function; extracting it would change control flow.")
                }
                known = false
            }
            for (type in types) {
                val name = expressions.render(type, propagation.textRange.startOffset)
                if (name == null) known = false else names.add(name)
            }
        }
        if (known) return "fails { ${names.joinToString(", ")} }"

        val callable = BloodExpressions.enclosingCallable(nodes.first())
        val handledOutside = generateSequence(nodes.first().parent) { it.parent }
            .takeWhile { it !== callable && it !is PsiFile && it.node.elementType !== T.CATCH_ARM }
            .any { it.node.elementType === T.TRY_EXPR || it.node.elementType === T.CATCH_EXPR }
        val row = callable?.takeIf { !handledOutside }?.let { BloodSignatures.clause(it, "fails") }
            ?: refuse("The selection passes on a failure whose type could not be determined, so the new function's `fails` row is unknown.")
        warnings.add("Some failure types could not be determined; the new function declares the whole `$row` row of the enclosing function.")
        return row
    }

    private fun rejectUnmarkedFailure(call: PsiElement) {
        val declaration = expressions.calleeDeclaration(call) ?: return
        if (BloodSignatures.clause(declaration, "fails") == null) return
        val user = generateSequence(call.parent) { it.parent }.first { it.node.elementType !== T.PAREN_EXPR }
        val marked = user.node.elementType === T.PROPAGATE_EXPR ||
            user.node.elementType === T.BINARY_EXPR && BloodExpressions.operator(user) === T.QQ
        if (!marked) refuse("`${snippet(call)}` can fail and is handled outside the selection; select the code that handles the failure too.")
    }

    // ------------------------------------------------------------------
    // Code that cannot move
    // ------------------------------------------------------------------

    private fun rejectUnmovableCode(nodes: List<PsiElement>, selection: TextRange) {
        for (token in BloodRefactorText.tokensIn(file, selection.startOffset, selection.endOffset)) {
            if (token.type !== T.KEYWORD) continue
            when (token.text) {
                "self" -> refuse("The selection uses `self`; extracting a free function cannot preserve the implicit receiver.")
                "Self" -> refuse("The selection uses the `Self` type; extracting a helper function cannot preserve the enclosing type context.")
            }
        }
        for (element in descendants(nodes)) {
            val scopes = when (element.node.elementType) {
                T.RETURN_EXPR, T.FAIL_EXPR -> emptySet()
                T.BREAK_EXPR, T.CONTINUE_EXPR -> setOf(T.LOOP_EXPR, T.FOR_EXPR, T.WHILE_EXPR)
                T.DEFER_EXPR, T.ERRDEFER_EXPR -> setOf(T.BLOCK)
                else -> continue
            }
            val staysInside = generateSequence(element.parent) { it.parent }.takeWhile { it !is PsiFile && selection.contains(it.textRange) }
                .any { it.node.elementType in scopes }
            if (!staysInside) {
                refuse(
                    "The selection contains `${BloodRefactorText.firstCodeLeaf(element)?.text}`, which cannot be moved into an " +
                        "extracted function without changing control flow.",
                )
            }
        }
    }

    private fun rejectTypeParameters(typeTexts: List<String>, offset: Int) {
        for (name in typeTexts.flatMap { text -> IDENTIFIER.findAll(text).map { it.value } }) {
            if (name == "Self") refuse("The new function's signature would use `Self`, which has no meaning outside the enclosing declaration.")
            if (expressions.model.resolveLocal(name, offset)?.kind === T.TYPE_PARAM) {
                refuse(
                    "The extracted signature would reference the enclosing type parameter `$name`, which is not in scope for a " +
                        "helper function. Select code that does not depend on type parameters.",
                )
            }
        }
    }

    private fun descendants(nodes: List<PsiElement>): List<PsiElement> =
        nodes.flatMap { PsiTreeUtil.collectElements(it) { true }.toList() }

    private fun snippet(element: PsiElement): String =
        BloodRefactorText.snippet(source, element.textRange.startOffset, element.textRange.endOffset)

    // ------------------------------------------------------------------
    // Name, placement and text
    // ------------------------------------------------------------------

    private class Target(val topLevel: PsiElement, val name: String, val ownerPrefix: String, val attributes: String) {
        val qualifiedName: String get() = ownerPrefix + name
    }

    private fun target(node: PsiElement, requestedName: String?): Target {
        val topLevel = generateSequence(node) { it.parent }.first { it.parent === file }
        val owners = (topLevel as? BloodNamedElementImpl)?.takeIf { it.kind === T.FN_DECL }?.ownerSegments.orEmpty()
        val name = chooseName(node.textRange.startOffset, requestedName, owners)
        // `@overflow(wrap)` changes what the arithmetic in the body means, so the body takes it along.
        val attributes = BloodExpressions.enclosingCallable(node)?.let { BloodExpressions.attributesOf(it) }.orEmpty()
            .filter { OVERFLOW.containsMatchIn(it.text) }.joinToString("") { it.text + "\n" }
        return Target(topLevel, name, owners.joinToString("") { "$it." }, attributes)
    }

    private fun chooseName(offset: Int, requestedName: String?, owners: List<String>): String {
        val namespace = expressions.model.namespaceAt(offset)
        val snapshot = BloodProjectIndex.getInstance(project).snapshot()
        fun isUsed(candidate: String): Boolean {
            val semantic = T.semanticName(candidate)
            if (owners.isEmpty() && expressions.model.resolveLocal(semantic, offset) != null) return true
            val declarations = expressions.model.topLevel + snapshot?.run { visibleFrom(file, byName[semantic].orEmpty()) }.orEmpty()
            return declarations.any { it.name == semantic && it.namespace == namespace && it.ownerSegments == owners }
        }
        if (requestedName != null) {
            if (requestedName.contains('.')) {
                refuse("Enter a plain function name such as `helper`; companion owner paths are selected from context.")
            }
            if (!BloodRefactorText.isValidIdentifier(requestedName)) {
                refuse("`$requestedName` is not a valid Blood identifier. Use a letter or `_` followed by letters, digits or `_`, or a raw identifier such as `r#type`.")
            }
            if (isUsed(requestedName)) {
                refuse("A declaration named `${owners.joinToString("") { "$it." }}$requestedName` already exists here; choose another name.")
            }
            return requestedName
        }
        return generateSequence(0) { it + 1 }.map { if (it == 0) "extracted" else "extracted_$it" }.first { !isUsed(it) }
    }

    private fun finish(
        target: Target,
        signature: Signature,
        returnType: String?,
        body: String,
        call: String,
        replacement: BloodTextEdit,
        mode: ExtractFunctionMode,
        selection: TextRange,
    ): Plan {
        rejectTypeParameters(
            signature.parameters.map { it.typeText } + listOfNotNull(returnType, signature.fails, signature.needs),
            selection.startOffset,
        )
        val header = listOfNotNull(
            "fn ${target.qualifiedName}(${signature.parameters.joinToString(", ") { "${it.name}: ${it.typeText}" }})",
            returnType?.let { "-> $it" },
            signature.needs,
            signature.fails,
        ).joinToString(" ")
        val functionText = "${target.attributes}$header {\n$body\n}"

        val declarationEnd = target.topLevel.textRange.endOffset
        val lineEnd = BloodRefactorText.lineEnd(source, declarationEnd)
        val rest = source.substring(declarationEnd, lineEnd).trimStart()
        val insertion = if (rest.isEmpty() || rest.startsWith("//")) {
            BloodTextEdit(TextRange.from(lineEnd, 0), "\n\n$functionText")
        } else {
            BloodTextEdit(TextRange.from(declarationEnd, 0), "\n\n$functionText\n")
        }
        val grown = replacement.replacement.length - replacement.range.length
        val nameOffset = insertion.range.startOffset + grown + 2 +
            target.attributes.length + "fn ".length + target.ownerPrefix.length
        val result = ExtractFunctionResult.Success(
            name = target.name,
            qualifiedName = target.qualifiedName,
            functionText = functionText,
            callText = call,
            parameters = signature.parameters,
            returnType = returnType,
            mode = mode,
            replacedRange = selection,
            insertedOffset = insertion.range.startOffset,
            warnings = warnings,
            nameOffset = nameOffset,
        )
        return Plan(source, listOf(insertion, replacement), result)
    }

    private companion object {
        val IDENTIFIER = Regex("[A-Za-z_][A-Za-z0-9_]*")
        val BORROWED_WORD = Regex("\\b(view|dyn|fn)\\b|->")

        /** `[T]`, but not an array `[T; 3]`. */
        val SLICE = Regex("\\[[^;\\]]*\\]")
        val OVERFLOW = Regex("^@\\s*overflow\\b")
        val RETHROW_ARM = Regex("=>\\s*\\?")
    }
}
