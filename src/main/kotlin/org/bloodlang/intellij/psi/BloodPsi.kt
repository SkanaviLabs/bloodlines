package org.bloodlang.intellij.psi

import com.intellij.extapi.psi.ASTWrapperPsiElement
import com.intellij.extapi.psi.PsiFileBase
import com.intellij.lang.ASTFactory
import com.intellij.lang.ASTNode
import com.intellij.navigation.ItemPresentation
import com.intellij.navigation.NavigationItem
import com.intellij.openapi.fileTypes.FileType
import com.intellij.openapi.project.Project
import com.intellij.psi.FileViewProvider
import com.intellij.psi.PsiCheckedRenameElement
import com.intellij.psi.PsiElement
import com.intellij.psi.PsiFile
import com.intellij.psi.PsiNameIdentifierOwner
import com.intellij.psi.PsiReference
import com.intellij.psi.impl.source.tree.LeafPsiElement
import com.intellij.psi.search.GlobalSearchScope
import com.intellij.psi.search.LocalSearchScope
import com.intellij.psi.search.SearchScope
import com.intellij.psi.tree.IElementType
import com.intellij.util.IncorrectOperationException
import org.bloodlang.intellij.BloodFileType
import org.bloodlang.intellij.BloodLanguage
import org.bloodlang.intellij.BloodTypes
import org.bloodlang.intellij.resolve.BloodReference
import javax.swing.Icon

/** PSI file for a Blood source file (`*.blood`). */
class BloodFile(viewProvider: FileViewProvider) : PsiFileBase(viewProvider, BloodLanguage) {
    override fun getFileType(): FileType = BloodFileType

    override fun toString(): String = "BloodFile:${name}"
}

/**
 * Base PSI element for every named Blood declaration: top-level functions,
 * structs, enums, constants, type aliases, traits, services, layers, bundles,
 * as well as parameters, type parameters and pattern binders.
 *
 * The declared identifier is always the single leaf under the [BloodTypes.NAME]
 * child; owner-path segments (for example `Line` in `fn Line.total`) are
 * separate [BloodReferenceExprImpl] children.
 */
class BloodNamedElementImpl(node: ASTNode) : ASTWrapperPsiElement(node), PsiNameIdentifierOwner, PsiCheckedRenameElement, NavigationItem {

    val kind: IElementType get() = node.elementType

    val isTopLevelKind: Boolean get() = kind in BloodTypes.TOP_LEVEL_NAMED_TYPES

    /**
     * Owner path segments preceding the declared name (for example `["Line"]`
     * in `fn Line.price`, or `["std", "arena", "Arena"]` in
     * `fn std.arena.Arena.new`). Empty for ordinary declarations and locals.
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
     * A top-level companion declaration such as `fn Line.price` (or
     * `layer Greeter.Plain`). Companions are reachable through qualified
     * `Type.name` lookup but value-receiver calls (`line.price()`) are
     * intentionally unresolved without type inference, so renaming a
     * companion would leave broken call sites behind. They are therefore
     * deliberately excluded from rename and Find Usages.
     */
    val isCompanion: Boolean get() = isTopLevelKind && ownerSegments.isNotEmpty()

    /** Name without the `r#` prefix of a raw identifier. */
    val semanticName: String?
        get() = nameLeaf()?.text?.let { BloodTypes.semanticName(it) }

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

    override fun setName(newName: String): PsiElement {
        if (isCompanion) {
            throw IncorrectOperationException(COMPANION_RENAME_MESSAGE)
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

    /**
     * Called by the platform rename pipeline before any usages are searched.
     * Refuses companion declarations so that programmatic renames cannot
     * bypass the UI-level refusal.
     */
    override fun checkSetName(newName: String) {
        if (isCompanion) {
            throw IncorrectOperationException(COMPANION_RENAME_MESSAGE)
        }
    }

    override fun getTextOffset(): Int = nameLeaf()?.textRange?.startOffset ?: super.getTextOffset()

    /**
     * Local bindings (parameters, type parameters, pattern binders) can only be
     * referenced from their own file, so searches and rename are narrowed to
     * that file. Top-level declarations use the project scope.
     */
    override fun getUseScope(): SearchScope =
        if (isTopLevelKind) GlobalSearchScope.projectScope(project) else LocalSearchScope(containingFile)

    override fun getPresentation(): ItemPresentation = object : ItemPresentation {
        // Show the exact source spelling, including the `r#` prefix of raw
        // identifiers, while getName() exposes the semantic name.
        override fun getPresentableText(): String? = nameLeaf()?.text ?: name
        override fun getLocationString(): String? {
            val file = containingFile as? BloodFile ?: return null
            return file.name
        }

        override fun getIcon(unused: Boolean): Icon? = null
    }

    companion object {
        const val COMPANION_RENAME_MESSAGE: String =
            "Companion declarations such as `fn Line.price` cannot be safely renamed: " +
                "value-receiver call sites (`line.price()`) are not resolved without type inference."
    }
}

/**
 * PSI element wrapping one identifier usage. It owns a single soft
 * [BloodReference] whose range covers the whole identifier.
 */
class BloodReferenceExprImpl(node: ASTNode) : ASTWrapperPsiElement(node) {

    private val bloodReference: BloodReference by lazy(LazyThreadSafetyMode.NONE) { BloodReference(this) }

    override fun getReference(): PsiReference = bloodReference

    override fun getReferences(): Array<PsiReference> = arrayOf(bloodReference)

    /** Semantic identifier text with `r#` stripped. */
    val identifierText: String
        get() = BloodTypes.semanticName(text)

    /** Replaces the identifier leaf text in place (used by rename). */
    fun replaceIdentifierText(newText: String) {
        val leafNode = node.findChildByType(BloodTypes.IDENTIFIER) ?: return
        val leaf = leafNode.psi
        if (leaf is LeafPsiElement) {
            leaf.replaceWithText(newText)
        } else {
            node.replaceChild(leafNode, ASTFactory.leaf(BloodTypes.IDENTIFIER, newText))
        }
    }
}

/** Creates PSI elements for AST nodes produced by [org.bloodlang.intellij.parser.BloodParser]. */
object BloodPsiCreator {
    fun createElement(node: ASTNode): PsiElement {
        val type = node.elementType
        if (node.firstChildNode == null) {
            return LeafPsiElement(type, node.text)
        }
        return when {
            type in BloodTypes.NAMED_TYPES -> BloodNamedElementImpl(node)
            type === BloodTypes.REFERENCE_EXPR -> BloodReferenceExprImpl(node)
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
