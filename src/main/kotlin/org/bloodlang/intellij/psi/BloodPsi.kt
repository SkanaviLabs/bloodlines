// Copyright 2026 Stanislav Yurin, AI Security Engineering LLC d/b/a Skanavi Labs
// SPDX-License-Identifier: Apache-2.0

package org.bloodlang.intellij.psi

import com.intellij.extapi.psi.ASTWrapperPsiElement
import com.intellij.extapi.psi.PsiFileBase
import com.intellij.lang.ASTFactory
import com.intellij.lang.ASTNode
import com.intellij.navigation.ItemPresentation
import com.intellij.navigation.NavigationItem
import com.intellij.openapi.fileTypes.FileType
import com.intellij.openapi.project.Project
import com.intellij.openapi.util.TextRange
import com.intellij.psi.FileViewProvider
import com.intellij.psi.PsiCheckedRenameElement
import com.intellij.psi.PsiElement
import com.intellij.psi.PsiFile
import com.intellij.psi.PsiFileFactory
import com.intellij.psi.PsiNameIdentifierOwner
import com.intellij.psi.PsiReference
import com.intellij.psi.impl.source.tree.LeafPsiElement
import com.intellij.psi.search.GlobalSearchScope
import com.intellij.psi.search.LocalSearchScope
import com.intellij.psi.search.SearchScope
import com.intellij.psi.tree.IElementType
import com.intellij.psi.util.PsiTreeUtil
import com.intellij.util.IncorrectOperationException
import org.bloodlang.intellij.BloodFileType
import org.bloodlang.intellij.BloodLanguage
import org.bloodlang.intellij.BloodTypes
import org.bloodlang.intellij.resolve.BloodFieldLabels
import org.bloodlang.intellij.resolve.BloodFieldReference
import org.bloodlang.intellij.resolve.BloodReference
import javax.swing.Icon

/** PSI file for a Blood source file (`*.blood`). */
class BloodFile(viewProvider: FileViewProvider) : PsiFileBase(viewProvider, BloodLanguage) {
    override fun getFileType(): FileType = BloodFileType

    override fun toString(): String = "BloodFile:${name}"
}

/** Shape of an enum variant payload declaration. */
enum class BloodVariantPayloadKind {
    /** Unit variant such as `.None` / `Open`. */
    UNIT,
    /** Tuple (positional) payload such as `Pt(u64, u64)`. */
    TUPLE,
    /** Named fields such as `Paid { at: u64 }`. */
    STRUCT,
}

/**
 * Base PSI element for every named Blood declaration:
 *
 *  * top-level functions, structs, enums, constants, type aliases, traits,
 *    services, layers and bundles;
 *  * member declarations: struct fields, enum variants and trait / service /
 *    layer / impl operations;
 *  * local bindings: parameters (including binders inside destructuring
 *    parameter patterns), type parameters and pattern binders.
 *
 * The declared identifier is always the single leaf under the [BloodTypes.NAME]
 * child (or, for a destructuring parameter wrapper, there is no NAME and no
 * named element is created). Owner-path segments (for example `Line` in
 * `fn Line.total`) are separate [BloodReferenceExprImpl] children.
 */
class BloodNamedElementImpl(node: ASTNode) : ASTWrapperPsiElement(node), PsiNameIdentifierOwner, PsiCheckedRenameElement, NavigationItem {

    val kind: IElementType get() = node.elementType

    val isTopLevelKind: Boolean get() = kind in BloodTypes.TOP_LEVEL_NAMED_TYPES

    /** True for declarations that are members of a type-like declaration or impl. */
    val isMemberDeclaration: Boolean get() = kind in BloodTypes.MEMBER_NAMED_TYPES

    val isField: Boolean get() = kind === BloodTypes.FIELD_DECL
    val isVariant: Boolean get() = kind === BloodTypes.VARIANT_DECL
    val isOperation: Boolean get() = kind === BloodTypes.OP_DECL

    /** Parameters, type parameters and pattern binders are file-local lexical bindings. */
    val isLocalBinding: Boolean
        get() = kind === BloodTypes.PARAM ||
            kind === BloodTypes.TYPE_PARAM ||
            kind === BloodTypes.BINDER

    /**
     * Owner path segments preceding the declared name (for example `["Line"]`
     * in `fn Line.price`, or `["std", "arena", "Arena"]` in
     * `fn std.arena.Arena.new`). Empty for ordinary declarations, members and
     * locals.
     */
    val ownerSegments: List<String>
        get() {
            val nameNode = node.findChildByType(BloodTypes.NAME) ?: return emptyList()
            val result = ArrayList<String>()
            var child = node.firstChildNode
            while (child != null && child !== nameNode) {
                if (child.elementType === BloodTypes.REFERENCE_EXPR) {
                    result.add(BloodTypes.semanticName(child.text))
                }
                child = child.treeNext
            }
            return result
        }

    /**
     * A top-level declaration written with an explicit owner path, such as
     * `fn Line.price` or `layer Greeter.Plain`. These declarations are ordinary
     * renameable named elements; receiver call sites are resolved by the
     * resolver once receiver types are inferred.
     */
    val isCompanion: Boolean get() = isTopLevelKind && ownerSegments.isNotEmpty()

    /** Name without the `r#` prefix of a raw identifier. */
    val semanticName: String?
        get() = nameLeaf()?.text?.let { BloodTypes.semanticName(it) }

    /** True when the declaration has a direct `priv` modifier child. */
    val isPrivateDeclaration: Boolean
        get() {
            var child = node.firstChildNode
            while (child != null) {
                if (child.elementType === BloodTypes.CONTEXTUAL_KEYWORD && child.text == "priv") return true
                child = child.treeNext
            }
            return false
        }

    // ------------------------------------------------------------------
    // Member ownership metadata
    // ------------------------------------------------------------------

    /**
     * Owning declaration container for member declarations:
     *
     *  * field -> enclosing struct, or the enum variant for struct-variant fields
     *  * enum variant -> enclosing enum
     *  * operation -> enclosing trait, service, layer or impl
     *
     * `null` for non-members.
     */
    val memberOwner: PsiElement?
        get() = when (kind) {
            BloodTypes.FIELD_DECL -> ancestorOfKinds(FIELD_OWNER_KINDS)
            BloodTypes.VARIANT_DECL -> ancestorOfKinds(VARIANT_OWNER_KINDS)
            BloodTypes.OP_DECL -> ancestorOfKinds(OP_OWNER_KINDS)
            else -> null
        }

    /** Element type of [memberOwner], or `null` for non-members. */
    val memberOwnerKind: IElementType? get() = memberOwner?.node?.elementType

    /** Semantic name of [memberOwner], or `null` when the owner is unnamed (for example an impl). */
    val memberOwnerName: String? get() = (memberOwner as? BloodNamedElementImpl)?.semanticName

    /**
     * Nearest type-like declaration enclosing this element (struct, enum,
     * trait, service, layer, bundle or type alias). For a field declared in a
     * struct variant this is the enum; for an operation it is the trait,
     * service or layer.
     */
    val enclosingType: BloodNamedElementImpl?
        get() {
            var parent = parent
            while (parent != null && parent !is PsiFile) {
                if (parent is BloodNamedElementImpl && parent.kind in BloodTypes.TYPE_LIKE_KINDS) return parent
                parent = parent.parent
            }
            return null
        }

    val enclosingTypeName: String? get() = enclosingType?.semanticName

    /**
     * Named owner path from the outermost type down to the direct owner, e.g.
     * `["Line"]` for `Line.qty`, `["Status", "Paid"]` for `Status.Paid.at`, and
     * `["Greeter", "Plain"]` for an op in `layer Greeter.Plain`. For an op in
     * an `impl` block this is empty because the impl header is not a named
     * declaration element.
     */
    val memberOwnerPath: List<String>
        get() {
            if (!isMemberDeclaration) return emptyList()
            val tail = ArrayList<String>()
            var current: PsiElement? = parent
            while (current != null && current !is PsiFile) {
                if (current is BloodNamedElementImpl) {
                    val name = current.semanticName
                    if (name != null) {
                        if (current.isTopLevelKind) {
                            val result = ArrayList<String>(current.ownerSegments.size + 1 + tail.size)
                            result.addAll(current.ownerSegments)
                            result.add(name)
                            result.addAll(tail)
                            return result
                        }
                        tail.add(0, name)
                    }
                }
                current = current.parent
            }
            return tail
        }

    /**
     * Dotted owner + name for a member declaration, e.g. `Line.qty`,
     * `Status.Paid`, `Status.Paid.at`, `Priced.price`, `Greeter.Plain.greet`.
     * `null` for non-members or unnamed malformed declarations.
     */
    val qualifiedMemberName: String?
        get() {
            if (!isMemberDeclaration) return null
            val name = semanticName ?: return null
            val ownerPath = memberOwnerPath
            if (ownerPath.isEmpty()) return name
            return (ownerPath + name).joinToString(".")
        }

    // ------------------------------------------------------------------
    // Type and payload metadata for semantic inference
    // ------------------------------------------------------------------

    /**
     * Declared type text (without surrounding whitespace) for fields, simple
     * parameters and constants; `null` when there is no type annotation.
     */
    val typeRange: TextRange?
        get() = when (kind) {
            BloodTypes.FIELD_DECL -> rangeAfterDirectColon(directChildStart(BloodTypes.EQ) ?: node.textRange.endOffset)
            BloodTypes.PARAM -> rangeAfterDirectColon(node.textRange.endOffset)
            BloodTypes.CONST_DECL -> rangeAfterDirectColon(directChildStart(BloodTypes.EQ) ?: node.textRange.endOffset)
            BloodTypes.TYPE_ALIAS_DECL -> {
                val eq = directChildStart(BloodTypes.EQ) ?: return null
                var child = node.firstChildNode
                var seenEq = false
                var end = node.textRange.endOffset
                while (child != null) {
                    if (!seenEq) {
                        if (child.elementType === BloodTypes.EQ) seenEq = true
                    } else if (isSignatureClauseOrBody(child.elementType, child.text)) {
                        end = child.startOffset
                        break
                    }
                    child = child.treeNext
                }
                trimmedRange(eq + 1, end)
            }
            else -> null
        }

    val typeText: String? get() = textOf(typeRange)

    /**
     * Return type text of a function or operation declaration (the portion
     * after the signature `->` and before any clause or body).
     */
    val returnTypeRange: TextRange?
        get() {
            if (kind !== BloodTypes.FN_DECL && kind !== BloodTypes.OP_DECL) return null
            val arrow = directChild(BloodTypes.ARROW) ?: return null
            val start = arrow.startOffset + arrow.textLength
            var child = arrow.treeNext
            var end = node.textRange.endOffset
            while (child != null) {
                if (isSignatureClauseOrBody(child.elementType, child.text)) {
                    end = child.startOffset
                    break
                }
                child = child.treeNext
            }
            return trimmedRange(start, end)
        }

    val returnTypeText: String? get() = textOf(returnTypeRange)

    /** Payload shape of an enum variant; [BloodVariantPayloadKind.UNIT] for non-variants. */
    val variantPayloadKind: BloodVariantPayloadKind
        get() {
            if (kind !== BloodTypes.VARIANT_DECL) return BloodVariantPayloadKind.UNIT
            var seenName = false
            var child = node.firstChildNode
            while (child != null) {
                when (child.elementType) {
                    BloodTypes.NAME -> seenName = true
                    BloodTypes.LPAREN -> if (seenName) return BloodVariantPayloadKind.TUPLE
                    BloodTypes.FIELD_LIST, BloodTypes.LBRACE -> if (seenName) return BloodVariantPayloadKind.STRUCT
                    else -> {}
                }
                child = child.treeNext
            }
            return BloodVariantPayloadKind.UNIT
        }

    /** Named fields of a struct variant (empty for other variants/kinds). */
    val variantFields: List<BloodNamedElementImpl>
        get() {
            if (kind !== BloodTypes.VARIANT_DECL) return emptyList()
            val fieldList = node.findChildByType(BloodTypes.FIELD_LIST) ?: return emptyList()
            val result = ArrayList<BloodNamedElementImpl>()
            var child = fieldList.firstChildNode
            while (child != null) {
                if (child.elementType === BloodTypes.FIELD_DECL) {
                    (child.psi as? BloodNamedElementImpl)?.let { result.add(it) }
                }
                child = child.treeNext
            }
            return result
        }

    /** Positional payload type texts of a tuple variant such as `["u64", "u64"]`. */
    val variantTupleTypeTexts: List<String>
        get() {
            if (kind !== BloodTypes.VARIANT_DECL) return emptyList()
            val lparen = node.findChildByType(BloodTypes.LPAREN) ?: return emptyList()
            val fileText = containingFile?.text ?: return emptyList()
            var depth = 0
            var contentStart = -1
            var i = lparen.startOffset
            val limit = node.textRange.endOffset.coerceAtMost(fileText.length)
            while (i < limit) {
                when (fileText[i]) {
                    '(' -> {
                        depth++
                        if (depth == 1) contentStart = i + 1
                    }
                    ')' -> {
                        depth--
                        if (depth == 0 && contentStart >= 0) {
                            return splitTopLevel(fileText.substring(contentStart, i), ',')
                        }
                    }
                }
                i++
            }
            return emptyList()
        }

    /** Number of positional/named payload slots declared by a variant. */
    val variantFieldCount: Int
        get() = when (variantPayloadKind) {
            BloodVariantPayloadKind.TUPLE -> variantTupleTypeTexts.size
            BloodVariantPayloadKind.STRUCT -> variantFields.size
            BloodVariantPayloadKind.UNIT -> 0
        }

    /** Fields of a struct declaration, or the named fields of a struct variant. */
    val fields: List<BloodNamedElementImpl>
        get() = when (kind) {
            BloodTypes.VARIANT_DECL -> variantFields
            BloodTypes.STRUCT_DECL -> directMembersOfList(BloodTypes.FIELD_LIST, BloodTypes.FIELD_DECL)
            else -> emptyList()
        }

    /** Variants of an enum declaration. */
    val variants: List<BloodNamedElementImpl>
        get() = if (kind === BloodTypes.ENUM_DECL) {
            directMembersOfList(BloodTypes.VARIANT_LIST, BloodTypes.VARIANT_DECL)
        } else {
            emptyList()
        }

    /** Parameters of a function, operation, test or layer header, in source order. */
    val parameters: List<BloodNamedElementImpl>
        get() {
            val paramList = node.findChildByType(BloodTypes.PARAM_LIST) ?: return emptyList()
            val result = ArrayList<BloodNamedElementImpl>()
            var child = paramList.firstChildNode
            while (child != null) {
                if (child.elementType === BloodTypes.PARAM) {
                    (child.psi as? BloodNamedElementImpl)?.let { result.add(it) }
                }
                child = child.treeNext
            }
            return result
        }

    private fun directMembersOfList(listType: IElementType, memberType: IElementType): List<BloodNamedElementImpl> {
        val list = node.findChildByType(listType) ?: return emptyList()
        val result = ArrayList<BloodNamedElementImpl>()
        var child = list.firstChildNode
        while (child != null) {
            if (child.elementType === memberType) {
                (child.psi as? BloodNamedElementImpl)?.let { result.add(it) }
            }
            child = child.treeNext
        }
        return result
    }

    // ------------------------------------------------------------------
    // PsiNamedElement / PsiNameIdentifierOwner
    // ------------------------------------------------------------------

    override fun getNameIdentifier(): PsiElement? = nameLeaf()

    private fun nameLeaf(): PsiElement? {
        val nameNode = node.findChildByType(BloodTypes.NAME) ?: return null
        return nameNode.psi.firstChild
    }

    /**
     * Semantic name: the spelling used by resolution, the word index and
     * Find Usages. Raw identifiers (`fn r#type`) report `type` because the
     * [org.bloodlang.intellij.findusages.BloodFindUsagesProvider] words scanner
     * indexes the identifier token as separate words (`r`, `type`). The raw
     * spelling stays available through [getNameIdentifier], [getText] and the
     * item presentation.
     */
    override fun getName(): String? = semanticName

    /**
     * Pattern shorthand fields (`Point { x }`) bind a local value and also name
     * the matched field. The binder element keeps its declaration role; its
     * primary reference points at the inferred field declaration.
     */
    private val patternFieldReference: BloodFieldReference?
        get() = if (kind === BloodTypes.BINDER && BloodFieldLabels.isPatternShorthandBinder(this)) BloodFieldReference(this) else null

    /** Explicit field labels directly inside a destructuring `PARAM` wrapper. */
    private val containerLabelReferences: List<BloodFieldReference>
        get() = if (kind === BloodTypes.PARAM) BloodFieldLabels.explicitLabelReferences(this) else emptyList()

    override fun getReference(): PsiReference? {
        patternFieldReference?.let { return it }
        val labels = containerLabelReferences
        return if (labels.size == 1) labels[0] else super.getReference()
    }

    override fun getReferences(): Array<PsiReference> {
        val fieldRef = patternFieldReference
        val labels = containerLabelReferences
        if (fieldRef == null && labels.isEmpty()) return super.getReferences()
        val result = ArrayList<PsiReference>(1 + labels.size)
        if (fieldRef != null) result.add(fieldRef)
        result.addAll(labels)
        return result.toTypedArray()
    }

    override fun setName(newName: String): PsiElement {
        if (kind === BloodTypes.BINDER && BloodFieldLabels.isPatternShorthandBinder(this)) {
            // `Point { x }` names the field `x` too: keep it as `Point { x: newName }`.
            nameLeaf()?.let { BloodFieldLabels.insertLabel(this, it.text) }
        }
        val leaf = nameLeaf()
        if (leaf is LeafPsiElement) {
            leaf.replaceWithText(newName)
            return this
        }
        val nameNode = node.findChildByType(BloodTypes.NAME)
            ?: throw IncorrectOperationException("Blood declaration has no name node: ${text}")
        val identifierNode = nameNode.findChildByType(BloodTypes.IDENTIFIER)
            ?: throw IncorrectOperationException("Blood declaration has no name identifier: ${text}")
        nameNode.replaceChild(identifierNode, ASTFactory.leaf(BloodTypes.IDENTIFIER, newName))
        return this
    }

    override fun checkSetName(newName: String) {
        // Platform rename pipeline hook: all named Blood declarations, including
        // companions and qualified layers, may be renamed.
    }

    override fun getTextOffset(): Int = nameLeaf()?.textRange?.startOffset ?: super.getTextOffset()

    /**
     * Local bindings (parameters, type parameters, pattern binders) can only be
     * referenced from their own file, so searches and rename are narrowed to
     * that file. Top-level declarations and member declarations (fields,
     * variants, operations) are visible across files and use the project scope.
     */
    override fun getUseScope(): SearchScope =
        if (isLocalBinding) LocalSearchScope(containingFile) else GlobalSearchScope.projectScope(project)

    override fun getPresentation(): ItemPresentation = object : ItemPresentation {
        // Show the exact source spelling, including the `r#` prefix of raw
        // identifiers, while getName() exposes the semantic name.
        override fun getPresentableText(): String? = nameLeaf()?.text ?: name
        override fun getLocationString(): String? {
            val file = containingFile as? BloodFile ?: return null
            return file.name
        }

        override fun getIcon(unused: Boolean): Icon? = this@BloodNamedElementImpl.getIcon(0)
    }

    // ------------------------------------------------------------------
    // Metadata helpers
    // ------------------------------------------------------------------

    private fun ancestorOfKinds(kinds: Set<IElementType>): PsiElement? {
        var parent = parent
        while (parent != null && parent !is PsiFile) {
            if (parent.node.elementType in kinds) return parent
            parent = parent.parent
        }
        return null
    }

    private fun directChild(type: IElementType): ASTNode? = node.findChildByType(type)

    private fun directChildStart(type: IElementType): Int? {
        var child = node.firstChildNode
        while (child != null) {
            if (child.elementType === type) return child.startOffset
            child = child.treeNext
        }
        return null
    }

    private fun rangeAfterDirectColon(endOffset: Int): TextRange? {
        val colon = directChild(BloodTypes.COLON) ?: return null
        val start = colon.startOffset + colon.textLength
        return trimmedRange(start, endOffset)
    }

    private fun trimmedRange(start: Int, end: Int): TextRange? {
        val fileText = containingFile?.text ?: return null
        var from = start.coerceIn(0, fileText.length)
        var to = end.coerceIn(from, fileText.length)
        while (from < to && fileText[from].isWhitespace()) from++
        while (to > from && fileText[to - 1].isWhitespace()) to--
        return if (from < to) TextRange(from, to) else null
    }

    private fun textOf(range: TextRange?): String? {
        val fileText = containingFile?.text ?: return null
        val r = range ?: return null
        return fileText.substring(r.startOffset, r.endOffset)
    }

    private fun isSignatureClauseOrBody(type: IElementType, text: String): Boolean = when (type) {
        BloodTypes.LBRACE, BloodTypes.SEMICOLON, BloodTypes.RBRACE, BloodTypes.FAT_ARROW,
        BloodTypes.STRUCT_LITERAL, BloodTypes.BLOCK, BloodTypes.ATTRIBUTE -> true
        BloodTypes.CONTEXTUAL_KEYWORD -> text in CLAUSE_WORDS
        BloodTypes.KEYWORD -> text in HARD_CLAUSE_WORDS
        else -> false
    }

    companion object {
        private val FIELD_OWNER_KINDS: Set<IElementType> = setOf(BloodTypes.VARIANT_DECL, BloodTypes.STRUCT_DECL)
        private val VARIANT_OWNER_KINDS: Set<IElementType> = setOf(BloodTypes.ENUM_DECL)
        private val OP_OWNER_KINDS: Set<IElementType> = setOf(
            BloodTypes.TRAIT_DECL, BloodTypes.SERVICE_DECL, BloodTypes.LAYER_DECL, BloodTypes.IMPL_DECL,
        )
        private val CLAUSE_WORDS: Set<String> = setOf("needs", "fails", "from", "where")
        private val HARD_CLAUSE_WORDS: Set<String> = setOf("requires", "ensures")

        private fun splitTopLevel(text: String, delimiter: Char): List<String> {
            val result = ArrayList<String>()
            var paren = 0
            var bracket = 0
            var brace = 0
            var angle = 0
            var start = 0
            for (i in text.indices) {
                when (text[i]) {
                    '(' -> paren++
                    ')' -> if (paren > 0) paren--
                    '[' -> bracket++
                    ']' -> if (bracket > 0) bracket--
                    '{' -> brace++
                    '}' -> if (brace > 0) brace--
                    '<' -> angle++
                    '>' -> if (angle > 0) angle--
                    delimiter -> if (paren == 0 && bracket == 0 && brace == 0 && angle == 0) {
                        val part = text.substring(start, i).trim()
                        if (part.isNotEmpty()) result.add(part)
                        start = i + 1
                    }
                }
            }
            val tail = text.substring(start).trim()
            if (tail.isNotEmpty()) result.add(tail)
            return result
        }
    }
}

/**
 * PSI element wrapping one identifier usage. It owns a single soft
 * [BloodReference] whose range covers the whole identifier.
 */
class BloodReferenceExprImpl(node: ASTNode) : ASTWrapperPsiElement(node) {

    private val bloodReference: BloodReference by lazy(LazyThreadSafetyMode.NONE) { BloodReference(this) }

    /**
     * Shorthand struct-literal and pattern fields (`Point { x }`) also name a
     * field on the inferred owner type. The ordinary [bloodReference] stays the
     * primary reference (so local/value resolution and rename keep working);
     * the field label reference is exposed alongside it for field Find Usages
     * and field rename.
     */
    private val fieldReference: BloodFieldReference?
        get() = if (BloodFieldLabels.isShorthandReference(this)) BloodFieldReference(this) else null

    override fun getReference(): PsiReference = bloodReference

    override fun getReferences(): Array<PsiReference> {
        val fieldRef = fieldReference ?: return arrayOf(bloodReference)
        return arrayOf(bloodReference, fieldRef)
    }

    /** Semantic identifier text with `r#` stripped. */
    val identifierText: String
        get() = BloodTypes.semanticName(text)

    /**
     * Writes a new name for the value this expression refers to. A shorthand
     * field keeps its label (`Point { x }` becomes `Point { x: y }`), and a
     * `$name` hole gets braces when the new name is a raw identifier, because
     * `$r#if` reads as `$r` followed by text.
     */
    fun replaceIdentifierText(newText: String) {
        if (BloodFieldLabels.isShorthandReference(this)) {
            BloodFieldLabels.insertLabel(this, text, newText)
            return
        }
        val hole = node.treeParent
        val nameStart = if (hole.elementType === BloodTypes.STRING_HOLE) hole.findChildByType(BloodTypes.STRING_NAME_START) else null
        if (nameStart != null && newText.startsWith("r#")) {
            val sample = PsiFileFactory.getInstance(project)
                .createFileFromText("hole.blood", BloodFileType, "fn f() { \"\${$newText}\" }")
            val braced = PsiTreeUtil.collectElements(sample) { it.node.elementType === BloodTypes.STRING_HOLE }.single()
            hole.treeParent.replaceChild(hole, braced.node.copyElement())
            return
        }
        (node.findChildByType(BloodTypes.IDENTIFIER)?.psi as? LeafPsiElement)?.replaceWithText(newText)
    }
}

/**
 * PSI element for a struct literal, call label or pattern container that exposes a
 * [BloodFieldReference] for each explicit `field:` label direct child. The
 * label identifier itself stays a plain leaf in the tree, so semantic
 * inference and existing label consumers keep the same AST shape.
 */
class BloodFieldLabelContainerImpl(node: ASTNode) : ASTWrapperPsiElement(node) {

    /** Not cached: the references hold label leaves, which a rename replaces. */
    private val fieldReferences: List<BloodFieldReference>
        get() {
            val labels = BloodFieldLabels.explicitLabelReferences(this)
            // `max: 2` in a call is a field label only when the callee takes a struct there.
            return if (node.elementType === BloodTypes.NAMED_ARGUMENT) labels.filter { it.resolve() != null } else labels
        }

    override fun getReference(): PsiReference? {
        val refs = fieldReferences
        return if (refs.size == 1) refs[0] else super.getReference()
    }

    override fun getReferences(): Array<PsiReference> {
        val refs = fieldReferences
        return if (refs.isEmpty()) super.getReferences() else refs.toTypedArray()
    }
}

/** Creates PSI elements for AST nodes produced by [org.bloodlang.intellij.parser.BloodParser]. */
object BloodPsiCreator {
    private val NAMED_NODE_TYPES: Set<IElementType> = BloodTypes.NAMED_TYPES

    fun createElement(node: ASTNode): PsiElement {
        val type = node.elementType
        if (node.firstChildNode == null) {
            return LeafPsiElement(type, node.text)
        }
        return when {
            // A destructuring parameter groups its pattern tokens without declaring
            // a single name; its binders are the named elements.
            type === BloodTypes.PARAM && node.findChildByType(BloodTypes.NAME) == null ->
                BloodFieldLabelContainerImpl(node)
            type in NAMED_NODE_TYPES -> BloodNamedElementImpl(node)
            type === BloodTypes.REFERENCE_EXPR -> BloodReferenceExprImpl(node)
            type === BloodTypes.TYPE_ARGUMENT_LIST -> BloodTypeArgumentListImpl(node)
            BloodFieldLabels.isFieldLabelContainerType(type) -> BloodFieldLabelContainerImpl(node)
            else -> ASTWrapperPsiElement(node)
        }
    }
}

/** Convenience accessor. */
val PsiElement.bloodFile: BloodFile? get() = containingFile as? BloodFile

/** Convenience accessor for the project of a PSI element. */
val PsiElement.bloodProject: Project get() = project

/** Convenience check for Blood files. */
val PsiFile.isBlood: Boolean get() = this is BloodFile
