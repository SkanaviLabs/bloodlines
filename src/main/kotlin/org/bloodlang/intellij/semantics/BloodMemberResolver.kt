package org.bloodlang.intellij.semantics

import com.intellij.psi.PsiElement
import com.intellij.psi.tree.IElementType
import org.bloodlang.intellij.BloodTypes as T
import org.bloodlang.intellij.psi.BloodFile
import org.bloodlang.intellij.psi.BloodNamedElementImpl
import org.bloodlang.intellij.resolve.BloodFileModel
import org.bloodlang.intellij.resolve.BloodProjectIndex
import org.bloodlang.intellij.resolve.BloodTopLevelDecl

internal class BloodParamSig(
    val name: String?,
    val type: BloodType,
    val isSelf: Boolean,
)

class BloodSemanticSession(
    val file: BloodFile,
    val model: BloodFileModel,
    val snapshot: BloodProjectIndex.Snapshot?,
) {
    val ctx = BloodTypeContext(file, snapshot)
    val semanticSnapshot: BloodSemanticProjectIndex.Snapshot? by lazy(LazyThreadSafetyMode.NONE) {
        if (file.project.isDisposed) null else BloodSemanticProjectIndex.getInstance(file.project).snapshot()
    }
    internal val members: BloodMemberResolver by lazy(LazyThreadSafetyMode.NONE) { BloodMemberResolver(this) }
    internal val inference: BloodExpressionInference by lazy(LazyThreadSafetyMode.NONE) { BloodExpressionInference(this) }
}

/**
 * Resolves static and instance members over [BloodType]s.
 *
 * Member resolution is always anchored to a resolved owner type (a project
 * declaration or a known prelude type); it never falls back to name-only
 * lookup among unrelated top-level declarations. Companion operations are
 * only considered when their owner path matches the receiver's type.
 */
internal class BloodMemberResolver(private val session: BloodSemanticSession) {

    // ------------------------------------------------------------------
    // Public entry points
    // ------------------------------------------------------------------

    fun resolveMember(
        receiver: BloodReceiver,
        name: String,
        refFile: BloodFile,
        refModel: BloodFileModel,
        isCall: Boolean,
    ): BloodMemberResolution? = when (receiver) {
        is BloodReceiver.TypeQualifier -> resolveStatic(receiver.type, name, refFile, refModel, isCall)
        is BloodReceiver.Value -> resolveInstance(receiver.type, name, refFile, refModel, isCall)
        is BloodReceiver.FunctionValue -> resolveInstanceOnCallableResult(receiver.callable, name, refFile, refModel, isCall)
        is BloodReceiver.Constructor -> null
        is BloodReceiver.BuiltinFunction -> null
    }

    // ------------------------------------------------------------------
    // Static (type-qualifier) members: variants, ops, companions, layers
    // ------------------------------------------------------------------

    private fun resolveStatic(
        type: BloodType,
        name: String,
        refFile: BloodFile,
        refModel: BloodFileModel,
        isCall: Boolean,
    ): BloodMemberResolution? {
        return when (type) {
            is BloodType.Resolved -> resolveStaticOnDecl(type, name, refFile, refModel)
            is BloodType.Builtin -> resolveStaticBuiltin(type, name)
            else -> null
        }
    }

    private fun resolveStaticOnDecl(
        type: BloodType.Resolved,
        name: String,
        refFile: BloodFile,
        refModel: BloodFileModel,
    ): BloodMemberResolution? {
        val decl = type.decl
        // Enum variants (Shape.Empty, Shape.Pt, Option.Some).
        if (decl.kind === T.ENUM_DECL) {
            variantResolution(decl, type.args, name)?.let { return it }
        }
        // Direct trait/service/layer operations reached through a type name
        // (existing plugin behaviour, preserved).
        if (decl.kind === T.TRAIT_DECL || decl.kind === T.SERVICE_DECL || decl.kind === T.LAYER_DECL) {
            val op = findDirectOp(decl, name)
            if (op != null) {
                return opResolution(
                    op = op,
                    ownerType = type,
                    fixedEnv = declTypeEnv(decl, type.args),
                    receiverType = null,
                    dropFirstParam = false,
                    kind = BloodMemberKind.OP,
                    name = name,
                )
            }
        }
        // Companions / layers declared for the type: `fn Line.price`, `layer Greeter.Plain`.
        val companions = BloodLookup.companionsForType(decl, name, refFile, refModel, session.snapshot)
        val companion = BloodLookup.pickCompanionDecl(companions, refFile)
        if (companion != null) {
            return companionResolution(companion, type, receiverType = null, dropFirstParam = false, name = name)
        }
        // A type alias delegates static members to its target.
        if (decl.kind === T.TYPE_ALIAS_DECL) {
            val target = resolveAliasTarget(decl, type.args) ?: return null
            if (target !is BloodType.Resolved || target.decl === decl) return null
            return resolveStatic(target, name, refFile, refModel, false)
        }
        return null
    }

    private fun resolveStaticBuiltin(type: BloodType.Builtin, name: String): BloodMemberResolution? {
        val ownerName = type.name
        val args = type.args
        // Prelude enum variants.
        if (ownerName == "Option") {
            if (name == "Some" || name == "None") {
                val payload = if (name == "Some") listOf(BloodType.TypeParam("T")) else emptyList()
                val named = if (name == "Some") mapOf("value" to BloodType.TypeParam("T")) else emptyMap()
                val info = BloodConstructorInfo(
                    target = null,
                    variantName = name,
                    enumDecl = null,
                    enumBuiltinName = "Option",
                    enumType = BloodType.Builtin("Option", args.ifEmpty { listOf(BloodType.TypeParam("T")) }),
                    genericParamNames = listOf("T"),
                    payloadTypes = payload,
                    namedFieldTypes = named,
                    qualifierArgs = args,
                )
                return BloodMemberResolution(null, BloodReceiver.Constructor(info), BloodMemberKind.VARIANT)
            }
            if (name in STATIC_CONSTRUCTOR_NAMES) {
                return BloodMemberResolution(null, BloodReceiver.BuiltinFunction(type, name), BloodMemberKind.BUILTIN)
            }
            return null
        }
        if (ownerName == "Result") {
            if (name == "Ok" || name == "Err") {
                val payloadType = if (name == "Ok") BloodType.TypeParam("T") else BloodType.TypeParam("E")
                val fieldName = if (name == "Ok") "value" else "error"
                val info = BloodConstructorInfo(
                    target = null,
                    variantName = name,
                    enumDecl = null,
                    enumBuiltinName = "Result",
                    enumType = BloodType.Builtin(
                        "Result",
                        args.ifEmpty { listOf(BloodType.TypeParam("T"), BloodType.TypeParam("E")) },
                    ),
                    genericParamNames = listOf("T", "E"),
                    payloadTypes = listOf(payloadType),
                    namedFieldTypes = mapOf(fieldName to payloadType),
                    qualifierArgs = args,
                )
                return BloodMemberResolution(null, BloodReceiver.Constructor(info), BloodMemberKind.VARIANT)
            }
            if (name in STATIC_CONSTRUCTOR_NAMES) {
                return BloodMemberResolution(null, BloodReceiver.BuiltinFunction(type, name), BloodMemberKind.BUILTIN)
            }
            return null
        }
        if (ownerName in BUILTIN_WITH_STATIC_CONSTRUCTORS) {
            if (name in STATIC_CONSTRUCTOR_NAMES) {
                return BloodMemberResolution(null, BloodReceiver.BuiltinFunction(type, name), BloodMemberKind.BUILTIN)
            }
            // `String.from_utf8`, `std.bytes.Bytes.of_str` and friends.
            if (name.startsWith("from_") || name.startsWith("with_") || name == "of_str") {
                return BloodMemberResolution(null, BloodReceiver.BuiltinFunction(type, name), BloodMemberKind.BUILTIN)
            }
        }
        return null
    }

    // ------------------------------------------------------------------
    // Instance members on values
    // ------------------------------------------------------------------

    private fun resolveInstance(
        type: BloodType,
        name: String,
        refFile: BloodFile,
        refModel: BloodFileModel,
        isCall: Boolean,
    ): BloodMemberResolution? {
        return when (type) {
            is BloodType.Resolved -> resolveInstanceOnResolved(type, name, refFile, refModel, isCall, HashSet())
            is BloodType.Builtin -> builtinMemberResolution(type, name)
            is BloodType.Slice -> builtinMemberResolution(BloodType.Slice(type.element), name)
            is BloodType.Array -> builtinMemberResolution(BloodType.Array(type.element, type.size), name)
            is BloodType.Tuple -> builtinMemberResolution(type, name)
            is BloodType.Function -> null
            is BloodType.TypeParam -> null
            BloodType.Unknown -> null
        }
    }

    private fun resolveInstanceOnResolved(
        type: BloodType.Resolved,
        name: String,
        refFile: BloodFile,
        refModel: BloodFileModel,
        isCall: Boolean,
        visitedAliases: MutableSet<PsiElement>,
    ): BloodMemberResolution? {
        val decl = type.decl
        val kind = decl.kind
        var fieldFallback: BloodMemberResolution? = null

        if (kind === T.STRUCT_DECL) {
            val field = findField(decl, name)
            if (field != null) {
                val fieldType = fieldTypeOf(decl, field, type.args)
                val target = BloodMemberNames.nameElement(field, name) ?: field
                val resolution = BloodMemberResolution(
                    target = target,
                    receiver = BloodReceiver.Value(fieldType ?: BloodType.Unknown),
                    kind = BloodMemberKind.FIELD,
                )
                if (!isCall) return resolution
                fieldFallback = resolution
            }
        }

        // Direct operations on trait/service/layer values.
        if (kind === T.TRAIT_DECL || kind === T.SERVICE_DECL || kind === T.LAYER_DECL) {
            val op = findDirectOp(decl, name)
            if (op != null) {
                return opResolution(
                    op = op,
                    ownerType = type,
                    fixedEnv = declTypeEnv(decl, type.args),
                    receiverType = type,
                    dropFirstParam = opFirstParamIsReceiver(op, type, refFile),
                    kind = BloodMemberKind.OP,
                    name = name,
                )
            }
            if (kind === T.LAYER_DECL) {
                val serviceType = layerServiceType(decl, refFile)
                if (serviceType != null) {
                    val hit = resolveInstance(serviceType, name, refFile, refModel, isCall)
                    if (hit != null) return hit
                }
            }
        }

        // Operations declared in `impl ... for Decl` blocks targeting this type.
        implResolution(type, name, refFile, isCall)?.let { return it }

        // Companions used as value-receiver methods: `line.price()` for `fn Line.price(l: Line)`.
        val companions = BloodLookup.companionsForType(decl, name, refFile, refModel, session.snapshot)
        val compatible = companions.filter { cand ->
            cand.kind === T.FN_DECL && companionReceiverCompatible(cand.element, type, refFile, refModel)
        }
        val picked = BloodLookup.pickCompanionDecl(compatible, refFile)
        if (picked != null) {
            return companionResolution(picked, type, receiverType = type, dropFirstParam = true, name = name)
        }

        if (fieldFallback != null) return fieldFallback

        // Type alias: delegate to the aliased type.
        if (kind === T.TYPE_ALIAS_DECL && visitedAliases.add(decl)) {
            val target = resolveAliasTarget(decl, type.args)
            if (target != null && !(target is BloodType.Resolved && target.decl === decl)) {
                when (target) {
                    is BloodType.Resolved -> {
                        val hit = resolveInstanceOnResolved(target, name, refFile, refModel, isCall, visitedAliases)
                        if (hit != null) return hit
                    }
                    is BloodType.Builtin -> return builtinMemberResolution(target, name)
                    else -> {}
                }
            }
        }

        // Builtin methods available on every type, such as `.clone()`.
        if (name == "clone") {
            return BloodMemberResolution(null, BloodReceiver.Value(type), BloodMemberKind.BUILTIN)
        }
        return null
    }

    private fun resolveInstanceOnCallableResult(
        callable: BloodCallable,
        name: String,
        refFile: BloodFile,
        refModel: BloodFileModel,
        isCall: Boolean,
    ): BloodMemberResolution? = null

    // ------------------------------------------------------------------
    // Companion functions / layers
    // ------------------------------------------------------------------

    private fun companionResolution(
        companion: BloodTopLevelDecl,
        ownerType: BloodType,
        receiverType: BloodType?,
        dropFirstParam: Boolean,
        name: String,
    ): BloodMemberResolution? {
        val element = companion.element
        val declFile = companion.file as? BloodFile ?: session.file
        val fixedEnv = HashMap<String, BloodType>()
        // If the owner declaration is generic, seed matching type parameter names
        // from the receiver/qualifier arguments.
        if (ownerType is BloodType.Resolved) {
            val ownerNames = BloodTypeSyntax.typeParamNamesOf(ownerType.decl)
            if (ownerNames.size == ownerType.args.size) {
                for (i in ownerNames.indices) fixedEnv[ownerNames[i]] = ownerType.args[i]
            }
        }
        return when (companion.kind) {
            T.FN_DECL -> {
                val callable = BloodCallable(
                    declaration = element,
                    file = declFile,
                    ownerType = ownerType,
                    fixedEnv = fixedEnv,
                    receiverType = receiverType,
                    dropFirstParam = dropFirstParam,
                )
                BloodMemberResolution(
                    target = element,
                    receiver = BloodReceiver.FunctionValue(callable),
                    kind = BloodMemberKind.COMPANION,
                )
            }
            T.LAYER_DECL -> {
                BloodMemberResolution(
                    target = element,
                    receiver = BloodReceiver.Value(BloodType.Resolved(element)),
                    kind = BloodMemberKind.LAYER,
                )
            }
            else -> {
                val receiver = if (companion.kind in T.TYPE_LIKE_KINDS) {
                    BloodReceiver.Value(BloodType.Resolved(element))
                } else {
                    null
                }
                BloodMemberResolution(target = element, receiver = receiver, kind = BloodMemberKind.COMPANION)
            }
        }
    }

    /**
     * Is the first parameter of a companion function compatible with a value
     * receiver? Companion `fn Line.price(l: Line)` matches `line.price()`;
     * `fn Other.price(o: Other)` never matches a `Line` receiver. Unknown or
     * generic parameter types are accepted conservatively.
     */
    private fun companionReceiverCompatible(
        fnDecl: PsiElement,
        receiverType: BloodType,
        refFile: BloodFile,
        refModel: BloodFileModel,
    ): Boolean {
        val declFile = fnDecl.containingFile as? BloodFile ?: return false
        val ctx = BloodTypeContext(declFile, session.snapshot)
        val env = HashMap<String, BloodType>()
        for (p in BloodTypeSyntax.typeParamNamesOf(fnDecl)) env[p] = BloodType.TypeParam(p)
        if (receiverType is BloodType.Resolved) {
            val ownerNames = BloodTypeSyntax.typeParamNamesOf(receiverType.decl)
            if (ownerNames.size == receiverType.args.size) {
                for (i in ownerNames.indices) env[ownerNames[i]] = receiverType.args[i]
            }
        }
        val params = parseParams(fnDecl, ctx, fnDecl.textRange.startOffset, env, receiverType)
        val first = params.firstOrNull() ?: return true
        if (first.isSelf) return true
        return receiverTypesCompatible(first.type, receiverType, refFile, refModel)
    }

    private fun receiverTypesCompatible(pattern: BloodType, actual: BloodType, refFile: BloodFile, refModel: BloodFileModel): Boolean {
        if (pattern == BloodType.Unknown) return true
        if (pattern is BloodType.TypeParam) return true
        val p = normalizeAlias(pattern)
        val a = normalizeAlias(actual)
        return when {
            p is BloodType.Resolved && a is BloodType.Resolved -> p.decl === a.decl
            p is BloodType.Builtin && a is BloodType.Builtin -> p.name == a.name
            p is BloodType.Builtin && p.name == "String" && a is BloodType.Builtin && a.name == "str" -> true
            p is BloodType.Builtin && p.name == "str" && a is BloodType.Builtin && a.name == "String" -> true
            p is BloodType.Builtin && p.name == "()" && a is BloodType.Builtin && a.name == "()" -> true
            else -> false
        }
    }

    // ------------------------------------------------------------------
    // Enum variants
    // ------------------------------------------------------------------

    private fun variantResolution(
        decl: BloodNamedElementImpl,
        qualifierArgs: List<BloodType>,
        name: String,
    ): BloodMemberResolution? {
        val variant = findVariant(decl, name) ?: return null
        val genericNames = BloodTypeSyntax.typeParamNamesOf(decl)
        val enumFile = decl.containingFile as? BloodFile ?: session.file
        val ctx = BloodTypeContext(enumFile, session.snapshot)
        val env = HashMap<String, BloodType>()
        if (qualifierArgs.size == genericNames.size) {
            for (i in genericNames.indices) env[genericNames[i]] = qualifierArgs[i]
        } else {
            for (g in genericNames) env[g] = BloodType.TypeParam(g)
        }
        val payload = variantPayloadTypes(variant, ctx, decl.textRange.startOffset, env, BloodType.Resolved(decl, qualifierArgs))
        val enumType = if (genericNames.isEmpty()) {
            BloodType.Resolved(decl, emptyList())
        } else if (qualifierArgs.isNotEmpty()) {
            BloodType.Resolved(decl, qualifierArgs)
        } else {
            BloodType.Resolved(decl, genericNames.map { BloodType.TypeParam(it) })
        }
        val info = BloodConstructorInfo(
            target = BloodMemberNames.nameElement(variant, name),
            variantName = name,
            enumDecl = decl,
            enumBuiltinName = null,
            enumType = enumType,
            genericParamNames = genericNames,
            payloadTypes = payload.ordered,
            namedFieldTypes = payload.named,
            qualifierArgs = qualifierArgs,
        )
        val target = BloodMemberNames.nameElement(variant, name) ?: variant
        return BloodMemberResolution(target, BloodReceiver.Constructor(info), BloodMemberKind.VARIANT)
    }

    private class VariantPayload(val ordered: List<BloodType>, val named: Map<String, BloodType>)

    private fun variantPayloadTypes(
        variant: PsiElement,
        ctx: BloodTypeContext,
        offset: Int,
        env: Map<String, BloodType>,
        ownerType: BloodType?,
    ): VariantPayload {
        val items = BloodPsiNav.significantChildren(variant)
        val ordered = ArrayList<BloodType>()
        val named = LinkedHashMap<String, BloodType>()
        var i = 0
        // Skip the variant name (first identifier/named item).
        while (i < items.size) {
            val el = items[i]
            val type = el.node.elementType
            if (type === T.IDENTIFIER || type === T.NAME || el === variant) break
            i++
        }
        if (i < items.size && (items[i].node.elementType === T.IDENTIFIER || items[i].node.elementType === T.NAME)) {
            i++
        }
        // Tuple payload `Pt(u64, u64)`.
        while (i < items.size && items[i].node.elementType !== T.LPAREN) {
            if (items[i].node.elementType === T.FIELD_LIST) break
            i++
        }
        if (i < items.size && items[i].node.elementType === T.LPAREN) {
            val parts = splitTopLevel(items, i + 1, items.size, T.RPAREN, T.COMMA)
            for ((start, end) in parts) {
                val parsed = BloodTypeSyntax.parseTypeItems(items, start, end, ctx, offset, env, ownerType)
                ordered.add(parsed ?: BloodType.Unknown)
            }
            return VariantPayload(ordered, named)
        }
        // Struct payload fields.
        val fieldList = items.firstOrNull { it.node.elementType === T.FIELD_LIST }
        if (fieldList != null) {
            for (field in BloodPsiNav.directChildrenOfType(fieldList, T.FIELD_DECL)) {
                val fieldName = BloodMemberNames.nameOf(field) ?: continue
                val fieldType = fieldTypeOfComposite(field, ctx, offset, env, ownerType)
                if (fieldType != null) {
                    ordered.add(fieldType)
                    named[fieldName] = fieldType
                }
            }
        }
        return VariantPayload(ordered, named)
    }

    // ------------------------------------------------------------------
    // Impl operations
    // ------------------------------------------------------------------

    private fun implResolution(
        receiverType: BloodType.Resolved,
        name: String,
        refFile: BloodFile,
        isCall: Boolean,
    ): BloodMemberResolution? {
        val decl = receiverType.decl
        val records = implRecordsFor(decl, refFile, session.semanticSnapshot)
        if (records.isEmpty()) return null
        val hits = ArrayList<BloodMemberResolution>()
        for (impl in records) {
            val implFile = impl.file
            val implCtx = BloodTypeContext(implFile, session.snapshot)
            val implItems = BloodPsiNav.significantChildren(impl.element)
            val patternEnv = HashMap<String, BloodType>()
            for (p in impl.typeParamNames) patternEnv[p] = BloodType.TypeParam(p)
            val targetPattern = BloodTypeSyntax.parseTypeItems(
                implItems,
                impl.targetStartIndex,
                impl.targetEndIndex,
                implCtx,
                impl.element.textRange.startOffset,
                patternEnv,
                null,
            )
            val fixedEnv = HashMap<String, BloodType>()
            if (targetPattern is BloodType.Resolved && targetPattern.decl === decl) {
                val bindable = impl.typeParamNames.toSet()
                if (targetPattern.args.size == receiverType.args.size) {
                    for (i in targetPattern.args.indices) {
                        BloodTypeUnify.unify(targetPattern.args[i], receiverType.args[i], fixedEnv, bindable)
                    }
                }
            }
            // Also keep any remaining impl type params as unresolved names.
            for (p in impl.typeParamNames) {
                if (!fixedEnv.containsKey(p)) fixedEnv[p] = BloodType.TypeParam(p)
            }
            for (op in BloodPsiNav.directChildrenOfType(impl.element, T.OP_DECL)) {
                val opName = BloodMemberNames.nameOf(op) ?: continue
                if (opName != name) continue
                val dropFirst = opFirstParamIsReceiver(op, receiverType, refFile)
                val callable = BloodCallable(
                    declaration = op,
                    file = implFile,
                    ownerType = receiverType,
                    fixedEnv = fixedEnv,
                    receiverType = receiverType,
                    dropFirstParam = dropFirst,
                )
                val target = BloodMemberNames.nameElement(op, name) ?: op
                hits.add(BloodMemberResolution(target, BloodReceiver.FunctionValue(callable), BloodMemberKind.OP))
            }
        }
        if (hits.isEmpty()) return null
        if (hits.size == 1) return hits[0]
        // Multiple impl operations with the same member name in different impl
        // blocks are ambiguous: resolve only if they point at the same PSI.
        val first = hits[0].target
        return if (hits.all { it.target === first }) hits[0] else null
    }

    // ------------------------------------------------------------------
    // Declaration member lookup helpers
    // ------------------------------------------------------------------

    fun findDirectOp(owner: PsiElement, name: String): PsiElement? {
        val ops = BloodPsiNav.directChildrenOfType(owner, T.OP_DECL)
        for (op in ops) {
            if (BloodMemberNames.nameOf(op) == name) return op
        }
        return null
    }

    private fun findField(structDecl: PsiElement, name: String): PsiElement? {
        val fieldList = BloodPsiNav.directChildrenOfType(structDecl, T.FIELD_LIST).firstOrNull()
            ?: return null
        for (field in BloodPsiNav.directChildrenOfType(fieldList, T.FIELD_DECL)) {
            if (BloodMemberNames.nameOf(field) == name) return field
        }
        return null
    }

    /** The name target of a field declared directly on [owner] (struct or struct variant). */
    fun findFieldNameElement(owner: PsiElement, name: String): PsiElement? {
        val field = findField(owner, name) ?: return null
        return BloodMemberNames.nameElement(field, name) ?: field
    }

    /** The name target of a named field of an enum struct variant. */
    fun variantFieldNameElement(
        enumDecl: BloodNamedElementImpl,
        args: List<BloodType>,
        variantName: String,
        fieldName: String,
    ): PsiElement? {
        val variant = findVariant(enumDecl, variantName) ?: return null
        return findFieldNameElement(variant, fieldName)
    }

    private fun findVariant(enumDecl: PsiElement, name: String): PsiElement? {
        val lists = BloodPsiNav.directChildrenOfType(enumDecl, T.VARIANT_LIST)
        val variants = ArrayList<PsiElement>()
        if (lists.isNotEmpty()) {
            for (list in lists) variants.addAll(BloodPsiNav.directChildrenOfType(list, T.VARIANT_DECL))
        }
        // Tolerate a parser that places variants directly under the enum.
        if (variants.isEmpty()) variants.addAll(BloodPsiNav.directChildrenOfType(enumDecl, T.VARIANT_DECL))
        for (variant in variants) {
            if (BloodMemberNames.nameOf(variant) == name) return variant
        }
        return null
    }

    fun fieldTypeOf(structDecl: BloodNamedElementImpl, field: PsiElement, structArgs: List<BloodType>): BloodType? {
        val file = structDecl.containingFile as? BloodFile ?: return null
        val ctx = BloodTypeContext(file, session.snapshot)
        val env = declTypeEnv(structDecl, structArgs)
        return fieldTypeOfComposite(field, ctx, structDecl.textRange.startOffset, env, BloodType.Resolved(structDecl, structArgs))
    }

    fun fieldTypeOfComposite(
        field: PsiElement,
        ctx: BloodTypeContext,
        offset: Int,
        env: Map<String, BloodType>,
        ownerType: BloodType?,
    ): BloodType? {
        val items = BloodPsiNav.significantChildren(field)
        var colon = -1
        for (i in items.indices) {
            if (items[i].node.elementType === T.COLON) {
                colon = i
                break
            }
        }
        if (colon < 0) return null
        var end = items.size
        for (i in colon + 1 until items.size) {
            if (items[i].node.elementType === T.EQ) {
                end = i
                break
            }
        }
        return BloodTypeSyntax.parseTypeItems(items, colon + 1, end, ctx, offset, env, ownerType)
    }

    fun declTypeEnv(decl: BloodNamedElementImpl, args: List<BloodType>): Map<String, BloodType> {
        val names = BloodTypeSyntax.typeParamNamesOf(decl)
        if (names.isEmpty()) return emptyMap()
        val env = LinkedHashMap<String, BloodType>()
        for (i in names.indices) {
            env[names[i]] = if (i < args.size) args[i] else BloodType.TypeParam(names[i])
        }
        return env
    }

    fun aliasTargetType(alias: BloodNamedElementImpl, args: List<BloodType>): BloodType? {
        val file = alias.containingFile as? BloodFile ?: return null
        val ctx = BloodTypeContext(file, session.snapshot)
        val items = BloodPsiNav.significantChildren(alias)
        var eq = -1
        for (i in items.indices) {
            if (items[i].node.elementType === T.EQ) {
                eq = i
                break
            }
        }
        if (eq < 0) return null
        var end = items.size
        for (i in eq + 1 until items.size) {
            val el = items[i]
            val type = el.node.elementType
            if (type === T.CONTEXTUAL_KEYWORD && el.text == "where") {
                end = i
                break
            }
            if (type === T.KEYWORD && el.text == "where") {
                end = i
                break
            }
        }
        val env = declTypeEnv(alias, args)
        return BloodTypeSyntax.parseTypeItems(
            items, eq + 1, end, ctx, alias.textRange.startOffset, env, null,
        )
    }

    fun resolveAliasTarget(alias: BloodNamedElementImpl, args: List<BloodType>): BloodType? =
        aliasTargetType(alias, args)

    private fun normalizeAlias(type: BloodType, visited: MutableSet<PsiElement> = HashSet()): BloodType {
        if (type !is BloodType.Resolved) return type
        if (type.decl.kind !== T.TYPE_ALIAS_DECL) return type
        if (!visited.add(type.decl)) return type
        val target = aliasTargetType(type.decl, type.args) ?: return type
        return normalizeAlias(target, visited)
    }

    private fun layerServiceType(layer: BloodNamedElementImpl, refFile: BloodFile): BloodType? {
        val file = layer.containingFile as? BloodFile ?: return null
        val ctx = BloodTypeContext(file, session.snapshot)
        val items = BloodPsiNav.significantChildren(layer)
        // `layer Greeter.Plain: Greeter { ... }`
        val nameIdx = items.indexOfFirst { it.text == (layer.name ?: "") && it.node.elementType === T.NAME }
        var colon = -1
        for (i in items.indices) {
            if (i > nameIdx && items[i].node.elementType === T.COLON) {
                colon = i
                break
            }
        }
        if (colon < 0) return null
        var end = items.size
        for (i in colon + 1 until items.size) {
            val el = items[i]
            val type = el.node.elementType
            if (type === T.LBRACE || el.text == "needs" || el.text == "fails" || el.text == "where") {
                end = i
                break
            }
        }
        return BloodTypeSyntax.parseTypeItems(
            items, colon + 1, end, ctx, layer.textRange.startOffset,
            BloodTypeSyntax.typeParamsInScope(layer), null,
        )
    }

    // ------------------------------------------------------------------
    // Operations
    // ------------------------------------------------------------------

    private fun opResolution(
        op: PsiElement,
        ownerType: BloodType?,
        fixedEnv: Map<String, BloodType>,
        receiverType: BloodType?,
        dropFirstParam: Boolean,
        kind: BloodMemberKind,
        name: String,
    ): BloodMemberResolution {
        val file = op.containingFile as? BloodFile ?: session.file
        val callable = BloodCallable(
            declaration = op,
            file = file,
            ownerType = ownerType,
            fixedEnv = fixedEnv,
            receiverType = receiverType,
            dropFirstParam = dropFirstParam && parseParamsForCheck(op, ownerType).firstOrNull()?.isSelf != true,
        )
        val target = BloodMemberNames.nameElement(op, name) ?: op
        return BloodMemberResolution(target, BloodReceiver.FunctionValue(callable), kind)
    }

    private fun parseParamsForCheck(op: PsiElement, ownerType: BloodType?): List<BloodParamSig> {
        val file = op.containingFile as? BloodFile ?: session.file
        val ctx = BloodTypeContext(file, session.snapshot)
        val env = HashMap<String, BloodType>()
        for (p in BloodTypeSyntax.typeParamNamesOf(op)) env[p] = BloodType.TypeParam(p)
        return parseParams(op, ctx, op.textRange.startOffset, env, ownerType)
    }

    private fun opFirstParamIsReceiver(op: PsiElement, ownerType: BloodType, refFile: BloodFile): Boolean {
        if (opDeclaresSelfReceiver(op)) return true
        val file = op.containingFile as? BloodFile ?: session.file
        val ctx = BloodTypeContext(file, session.snapshot)
        val env = HashMap<String, BloodType>()
        for (p in BloodTypeSyntax.typeParamNamesOf(op)) env[p] = BloodType.TypeParam(p)
        val params = parseParams(op, ctx, op.textRange.startOffset, env, ownerType)
        val first = params.firstOrNull() ?: return false
        if (first.isSelf) return true
        return receiverTypesCompatible(first.type, ownerType, refFile, session.model)
    }

    fun opDeclaresSelfReceiver(op: PsiElement): Boolean {
        val paramList = BloodPsiNav.directChildrenOfType(op, T.PARAM_LIST).firstOrNull() ?: return false
        val items = BloodPsiNav.significantChildren(paramList)
        for (el in items) {
            val type = el.node.elementType
            if (type === T.PARAM) {
                val name = (el as? BloodNamedElementImpl)?.semanticName ?: BloodMemberNames.nameOf(el)
                return name == "self"
            }
            if (type === T.KEYWORD && el.text == "self") return true
            if (type === T.LPAREN) continue
            if (type === T.KEYWORD || type === T.AT || type === T.ATTRIBUTE) continue
        }
        return false
    }

    // ------------------------------------------------------------------
    // Signatures
    // ------------------------------------------------------------------

    fun parseParams(
        decl: PsiElement,
        ctx: BloodTypeContext,
        offset: Int,
        env: Map<String, BloodType>,
        ownerType: BloodType?,
    ): List<BloodParamSig> {
        val paramList = BloodPsiNav.directChildrenOfType(decl, T.PARAM_LIST).firstOrNull() ?: return emptyList()
        val items = BloodPsiNav.significantChildren(paramList)
        val result = ArrayList<BloodParamSig>()
        var i = 0
        while (i < items.size) {
            val el = items[i]
            val type = el.node.elementType
            when {
                type === T.PARAM -> {
                    val name = (el as? BloodNamedElementImpl)?.semanticName ?: BloodMemberNames.nameOf(el)
                    val paramType = paramTypeOf(el, ctx, offset, env, ownerType)
                    result.add(BloodParamSig(name, paramType ?: BloodType.Unknown, name == "self"))
                    i++
                }
                type === T.KEYWORD && el.text == "self" -> {
                    i++
                    var paramType: BloodType = ownerType ?: BloodType.Unknown
                    if (i < items.size && items[i].node.elementType === T.COLON) {
                        val start = i + 1
                        var end = start
                        while (end < items.size) {
                            val t = items[end].node.elementType
                            if (t === T.COMMA || t === T.RPAREN) break
                            end++
                        }
                        paramType = BloodTypeSyntax.parseTypeItems(items, start, end, ctx, offset, env, ownerType)
                            ?: ownerType ?: BloodType.Unknown
                        i = end
                    }
                    result.add(BloodParamSig("self", paramType, true))
                }
                type === T.PARAM_LIST -> {
                    // Nested (unexpected) parameter lists are skipped.
                    i++
                }
                else -> i++
            }
        }
        return result
    }

    fun paramTypeOf(
        param: PsiElement,
        ctx: BloodTypeContext,
        offset: Int,
        env: Map<String, BloodType>,
        ownerType: BloodType?,
    ): BloodType? {
        val items = BloodPsiNav.significantChildren(param)
        var colon = -1
        for (i in items.indices) {
            if (items[i].node.elementType === T.COLON) {
                colon = i
                break
            }
        }
        if (colon < 0) return null
        // The PARAM composite ends after the type; default values are siblings.
        return BloodTypeSyntax.parseTypeItems(items, colon + 1, items.size, ctx, offset, env, ownerType)
    }

    fun returnTypeOf(
        decl: PsiElement,
        ctx: BloodTypeContext,
        env: Map<String, BloodType>,
        ownerType: BloodType?,
    ): BloodType {
        val items = BloodPsiNav.significantChildren(decl)
        var paramListIdx = -1
        for (i in items.indices) {
            if (items[i].node.elementType === T.PARAM_LIST) {
                paramListIdx = i
                break
            }
        }
        var arrow = -1
        for (i in (paramListIdx + 1).coerceAtLeast(0) until items.size) {
            if (items[i].node.elementType === T.ARROW) {
                arrow = i
                break
            }
            // Stop if the body starts before any arrow (e.g. trait op without return).
            val type = items[i].node.elementType
            if (type === T.BLOCK || type === T.LBRACE || type === T.SEMICOLON) break
        }
        if (arrow < 0) {
            // A declaration with a body and no arrow returns unit; an operation
            // signature without an arrow also defaults to unit.
            return BloodType.Builtin("()")
        }
        var end = items.size
        for (i in arrow + 1 until items.size) {
            val el = items[i]
            val type = el.node.elementType
            if (type === T.BLOCK || type === T.LBRACE || type === T.RBRACE ||
                type === T.SEMICOLON || type === T.ATTRIBUTE
            ) {
                end = i
                break
            }
            if (type === T.CONTEXTUAL_KEYWORD &&
                (el.text == "needs" || el.text == "fails" || el.text == "where" || el.text == "from")
            ) {
                end = i
                break
            }
            if (type === T.KEYWORD && (el.text == "requires" || el.text == "ensures" || el.text == "where")) {
                end = i
                break
            }
        }
        val parsed = BloodTypeSyntax.parseTypeItems(
            items, arrow + 1, end, ctx, decl.textRange.startOffset, env, ownerType,
        )
        return parsed ?: BloodType.Unknown
    }

    /**
     * Applies a call to [callable] with the inferred argument types, unifying
     * generic parameters from the receiver and arguments before resolving the
     * declared return type.
     */
    fun callReturnType(
        callable: BloodCallable,
        argTypes: List<BloodType>,
        explicitTypeArgs: List<BloodType> = emptyList(),
    ): BloodType? {
        val decl = callable.declaration
        val file = callable.file
        val ctx = BloodTypeContext(file, session.snapshot)
        val env = HashMap<String, BloodType>(callable.fixedEnv)
        val bindable = LinkedHashSet<String>()
        val localTypeParams = BloodTypeSyntax.typeParamNamesOf(decl)
        for ((index, p) in localTypeParams.withIndex()) {
            if (index < explicitTypeArgs.size) {
                env[p] = explicitTypeArgs[index]
            } else if (!env.containsKey(p)) {
                env[p] = BloodType.TypeParam(p)
                bindable.add(p)
            }
        }
        val ownerType = callable.ownerType
        val params = parseParams(decl, ctx, decl.textRange.startOffset, env, ownerType)
        var p = 0
        if (callable.dropFirstParam && p < params.size) {
            if (callable.receiverType != null) {
                BloodTypeUnify.unify(params[p].type, callable.receiverType, env, bindable)
            }
            p++
        }
        for (arg in argTypes) {
            while (p < params.size && params[p].isSelf) {
                if (callable.receiverType != null) {
                    BloodTypeUnify.unify(params[p].type, callable.receiverType, env, bindable)
                }
                p++
            }
            if (p < params.size) {
                BloodTypeUnify.unify(params[p].type, arg, env, bindable)
                p++
            }
        }
        while (p < params.size) {
            if (params[p].isSelf && callable.receiverType != null) {
                BloodTypeUnify.unify(params[p].type, callable.receiverType, env, bindable)
            }
            p++
        }
        return returnTypeOf(decl, ctx, env, ownerType)
    }

    // ------------------------------------------------------------------
    // Builtin / prelude member types
    // ------------------------------------------------------------------

    // ------------------------------------------------------------------
    // Expected-type / variant / unification helpers
    // ------------------------------------------------------------------

    /** Normalizes a type alias to its aliased type (preserving concrete arguments). */
    fun normalizeAliasType(type: BloodType): BloodType = normalizeAlias(type)

    /**
     * Resolves an enum variant on an expected type only: project enum
     * declarations and prelude `Option`/`Result`. Never falls back to a
     * same-named variant on an unrelated enum.
     */
    fun resolveVariantOnType(type: BloodType, name: String): BloodMemberResolution? {
        return when (val normalized = normalizeAliasType(type)) {
            is BloodType.Resolved -> {
                val decl = normalized.decl
                if (decl.kind !== T.ENUM_DECL) return null
                variantResolution(decl, normalized.args, name)
            }
            is BloodType.Builtin -> {
                if (normalized.name != "Option" && normalized.name != "Result") return null
                resolveStaticBuiltin(normalized, name)?.takeIf { it.kind === BloodMemberKind.VARIANT }
            }
            else -> null
        }
    }

    /**
     * Unifies compatible result/branch types. Returns `null` when two types
     * are incompatible or one of them is unknown, so a caller never picks a
     * random branch type.
     */
    fun unifyResultTypes(types: List<BloodType>): BloodType? {
        if (types.isEmpty()) return null
        var result: BloodType = types[0]
        if (result == BloodType.Unknown) return null
        for (i in 1 until types.size) {
            val next = types[i]
            if (next == BloodType.Unknown) return null
            result = unifyPair(result, next) ?: return null
        }
        return if (result == BloodType.Unknown) null else result
    }

    private fun unifyPair(a: BloodType, b: BloodType): BloodType? {
        val na = normalizeAliasType(a)
        val nb = normalizeAliasType(b)
        if (na == BloodType.Unknown || nb == BloodType.Unknown) return null
        if (na is BloodType.TypeParam) return nb
        if (nb is BloodType.TypeParam) return na
        if (na.displayName() == nb.displayName()) return na
        return when {
            na is BloodType.Resolved && nb is BloodType.Resolved && na.decl === nb.decl -> {
                when {
                    na.args.isEmpty() -> nb
                    nb.args.isEmpty() -> na
                    na.args.size != nb.args.size -> null
                    else -> {
                        val args = ArrayList<BloodType>(na.args.size)
                        for (i in na.args.indices) {
                            args.add(unifyPair(na.args[i], nb.args[i]) ?: return null)
                        }
                        BloodType.Resolved(na.decl, args)
                    }
                }
            }
            na is BloodType.Builtin && nb is BloodType.Builtin && na.name == nb.name -> {
                when {
                    na.args.isEmpty() -> nb
                    nb.args.isEmpty() -> na
                    na.args.size != nb.args.size -> null
                    else -> {
                        val args = ArrayList<BloodType>(na.args.size)
                        for (i in na.args.indices) {
                            args.add(unifyPair(na.args[i], nb.args[i]) ?: return null)
                        }
                        BloodType.Builtin(na.name, args)
                    }
                }
            }
            na is BloodType.Tuple && nb is BloodType.Tuple && na.elements.size == nb.elements.size -> {
                val elements = ArrayList<BloodType>(na.elements.size)
                for (i in na.elements.indices) {
                    elements.add(unifyPair(na.elements[i], nb.elements[i]) ?: return null)
                }
                BloodType.Tuple(elements)
            }
            na is BloodType.Slice && nb is BloodType.Slice ->
                unifyPair(na.element, nb.element)?.let { BloodType.Slice(it) }
            na is BloodType.Array && nb is BloodType.Array -> {
                if (na.size != null && nb.size != null && na.size != nb.size) return null
                unifyPair(na.element, nb.element)?.let { BloodType.Array(it, na.size ?: nb.size) }
            }
            na is BloodType.Slice && nb is BloodType.Array ->
                unifyPair(na.element, nb.element)?.let { BloodType.Slice(it) }
            na is BloodType.Array && nb is BloodType.Slice ->
                unifyPair(na.element, nb.element)?.let { BloodType.Slice(it) }
            na is BloodType.Function && nb is BloodType.Function && na.params.size == nb.params.size -> {
                val params = ArrayList<BloodType>(na.params.size)
                for (i in na.params.indices) {
                    params.add(unifyPair(na.params[i], nb.params[i]) ?: return null)
                }
                val ret = unifyPair(na.ret, nb.ret) ?: return null
                BloodType.Function(params, ret)
            }
            else -> null
        }
    }

    /** Expected type of the argument at [argIndex] for a callable/constructor receiver. */
    fun expectedArgumentType(receiver: BloodReceiver, argIndex: Int): BloodType? {
        return when (receiver) {
            is BloodReceiver.FunctionValue -> {
                val callable = receiver.callable
                val ctx = BloodTypeContext(callable.file, session.snapshot)
                val env = HashMap<String, BloodType>(callable.fixedEnv)
                for (p in BloodTypeSyntax.typeParamNamesOf(callable.declaration)) {
                    if (!env.containsKey(p)) env[p] = BloodType.TypeParam(p)
                }
                val params = parseParams(
                    callable.declaration, ctx, callable.declaration.textRange.startOffset,
                    env, callable.ownerType,
                )
                var p = 0
                if (callable.dropFirstParam && p < params.size) p++
                var arg = 0
                while (p < params.size) {
                    if (params[p].isSelf) {
                        p++
                        continue
                    }
                    if (arg == argIndex) return params[p].type
                    arg++
                    p++
                }
                null
            }
            is BloodReceiver.Constructor -> {
                val info = receiver.info
                val raw = info.payloadTypes.getOrNull(argIndex)
                    ?: info.namedFieldTypes.values.toList().getOrNull(argIndex)
                substituteConstructorField(info, raw)
            }
            else -> null
        }
    }

    /** Expected type of a named argument (`label: value` / `label = value`). */
    fun expectedNamedArgumentType(receiver: BloodReceiver, label: String): BloodType? {
        return when (receiver) {
            is BloodReceiver.FunctionValue -> {
                val callable = receiver.callable
                val ctx = BloodTypeContext(callable.file, session.snapshot)
                val env = HashMap<String, BloodType>(callable.fixedEnv)
                for (p in BloodTypeSyntax.typeParamNamesOf(callable.declaration)) {
                    if (!env.containsKey(p)) env[p] = BloodType.TypeParam(p)
                }
                val params = parseParams(
                    callable.declaration, ctx, callable.declaration.textRange.startOffset,
                    env, callable.ownerType,
                )
                params.firstOrNull { it.name == label && !it.isSelf }?.type
            }
            is BloodReceiver.Constructor -> {
                substituteConstructorField(receiver.info, receiver.info.namedFieldTypes[label])
            }
            else -> null
        }
    }

    private fun substituteConstructorField(info: BloodConstructorInfo, raw: BloodType?): BloodType? {
        if (raw == null) return null
        if (info.genericParamNames.isNotEmpty() && info.qualifierArgs.size == info.genericParamNames.size) {
            val env = HashMap<String, BloodType>()
            for (i in info.genericParamNames.indices) env[info.genericParamNames[i]] = info.qualifierArgs[i]
            return raw.substitute(env)
        }
        return raw
    }

    /**
     * Failure types declared syntactically on a callable signature:
     * `fails { A, B }` or `fails A`, resolved in the declaration's namespace
     * and generic environment.
     */
    fun failsTypesOf(
        declaration: PsiElement,
        file: BloodFile,
        fixedEnv: Map<String, BloodType>,
        ownerType: BloodType?,
    ): List<BloodType> {
        val ctx = BloodTypeContext(file, session.snapshot)
        val env = HashMap<String, BloodType>(fixedEnv)
        for (p in BloodTypeSyntax.typeParamNamesOf(declaration)) {
            if (!env.containsKey(p)) env[p] = BloodType.TypeParam(p)
        }
        val items = BloodPsiNav.significantChildren(declaration)
        val result = ArrayList<BloodType>()
        var i = 0
        while (i < items.size) {
            val el = items[i]
            val type = el.node.elementType
            val isFails = (type === T.CONTEXTUAL_KEYWORD && el.text.trim() == "fails") ||
                (type === T.IDENTIFIER && el.firstChild == null && el.text == "fails")
            if (!isFails) {
                i++
                continue
            }
            i++
            if (i < items.size && items[i].node.elementType === T.LBRACE) {
                i++
                var depthParen = 0
                var depthBracket = 0
                var depthAngle = 0
                var depthBrace = 1
                var partStart = i
                while (i < items.size) {
                    val it = items[i]
                    val t = it.node.elementType
                    when (t) {
                        T.LBRACE -> depthBrace++
                        T.RBRACE -> {
                            depthBrace--
                            if (depthBrace == 0) {
                                if (i > partStart) {
                                    BloodTypeSyntax.parseTypeItems(
                                        items, partStart, i, ctx, declaration.textRange.startOffset, env, ownerType,
                                    )?.let { result.add(it) }
                                }
                                i++
                                break
                            }
                        }
                        T.LPAREN -> depthParen++
                        T.RPAREN -> if (depthParen > 0) depthParen--
                        T.LBRACKET -> depthBracket++
                        T.RBRACKET -> if (depthBracket > 0) depthBracket--
                        T.LT -> depthAngle++
                        T.GT -> if (depthAngle > 0) depthAngle--
                        T.SHR -> depthAngle = (depthAngle - 2).coerceAtLeast(0)
                        T.COMMA -> if (depthParen == 0 && depthBracket == 0 && depthAngle == 0) {
                            if (i > partStart) {
                                BloodTypeSyntax.parseTypeItems(
                                    items, partStart, i, ctx, declaration.textRange.startOffset, env, ownerType,
                                )?.let { result.add(it) }
                            }
                            partStart = i + 1
                        }
                        else -> {}
                    }
                    i++
                }
            } else {
                var end = i
                while (end < items.size) {
                    val it = items[end]
                    val t = it.node.elementType
                    if (t === T.BLOCK || t === T.LBRACE || t === T.RBRACE ||
                        t === T.SEMICOLON || t === T.ATTRIBUTE || t === T.ARROW
                    ) break
                    if (t === T.CONTEXTUAL_KEYWORD &&
                        (it.text == "needs" || it.text == "where" || it.text == "from")
                    ) break
                    if (t === T.KEYWORD &&
                        (it.text == "requires" || it.text == "ensures" || it.text == "where")
                    ) break
                    end++
                }
                BloodTypeSyntax.parseTypeItems(
                    items, i, end, ctx, declaration.textRange.startOffset, env, ownerType,
                )?.let { result.add(it) }
                i = end
            }
        }
        return result
    }

    fun builtinMemberResolution(owner: BloodType, name: String): BloodMemberResolution? {
        val result = builtinMemberType(owner, name) ?: return null
        return BloodMemberResolution(null, BloodReceiver.Value(result), BloodMemberKind.BUILTIN)
    }

    fun builtinMemberType(owner: BloodType, name: String): BloodType? {
        if (name == "clone") return owner
        when (owner) {
            is BloodType.Slice -> {
                val elem = owner.element
                return when (name) {
                    "len" -> BloodType.Builtin("u64")
                    "is_empty", "contains", "starts_with", "ends_with" -> BloodType.Builtin("bool")
                    "view_of", "slice", "slice_mut", "items" -> owner
                    "get" -> elem
                    "get_view", "get_cloned", "first", "last" -> BloodType.Builtin("Option", listOf(elem))
                    "push", "clear", "sort", "sort_by" -> BloodType.Builtin("()")
                    "to_str" -> BloodType.Builtin("str")
                    else -> null
                }
            }
            is BloodType.Array -> return builtinMemberType(BloodType.Slice(owner.element), name)
            is BloodType.Tuple -> return when (name) {
                "len" -> BloodType.Builtin("u64")
                else -> null
            }
            is BloodType.Builtin -> {
                val typeName = owner.name
                val args = owner.args
                fun arg(i: Int): BloodType = args.getOrNull(i) ?: BloodType.TypeParam("T")
                when (typeName) {
                    "str", "String", "Substring" -> return when (name) {
                        "len", "find", "find_from", "floor_char_boundary", "count" -> BloodType.Builtin("u64")
                        "is_empty", "starts_with", "ends_with", "contains", "is_char_boundary", "eq" -> BloodType.Builtin("bool")
                        "trim", "to_str", "replace", "to_owned", "join" -> BloodType.Builtin("str")
                        "split" -> BloodType.Builtin("Vec", listOf(BloodType.Builtin("str")))
                        "lines" -> BloodType.Builtin("Vec", listOf(BloodType.Builtin("str")))
                        "chars" -> BloodType.Builtin("Chars")
                        "byte" -> BloodType.Builtin("u8")
                        "push" -> BloodType.Builtin("()")
                        else -> numericConversion(typeName, name)
                    }
                    "Vec" -> return when (name) {
                        "len" -> BloodType.Builtin("u64")
                        "is_empty", "contains" -> BloodType.Builtin("bool")
                        "get", "pop" -> arg(0)
                        "get_view", "get_cloned", "first", "last" -> BloodType.Builtin("Option", listOf(arg(0)))
                        "slice", "clone", "to_vec" -> BloodType.Builtin("Vec", listOf(arg(0)))
                        "view_of", "slice_mut", "items" -> BloodType.Slice(arg(0))
                        "push", "clear", "sort", "sort_by", "retain" -> BloodType.Builtin("()")
                        "map" -> BloodType.Builtin("Vec", listOf(BloodType.TypeParam("U")))
                        "filter" -> BloodType.Builtin("Vec", listOf(arg(0)))
                        else -> null
                    }
                    "Option" -> return when (name) {
                        "is_some", "is_none" -> BloodType.Builtin("bool")
                        "unwrap_or", "value" -> arg(0)
                        "map", "and_then", "or", "take" -> BloodType.Builtin("Option", listOf(BloodType.TypeParam("U")))
                        "ok_or" -> BloodType.Builtin("Result", listOf(arg(0), BloodType.TypeParam("E")))
                        else -> null
                    }
                    "Result" -> return when (name) {
                        "is_ok", "is_err" -> BloodType.Builtin("bool")
                        "ok" -> BloodType.Builtin("Option", listOf(arg(0)))
                        "err" -> BloodType.Builtin("Option", listOf(arg(1)))
                        "unwrap_or", "value" -> arg(0)
                        "error" -> arg(1)
                        "map" -> BloodType.Builtin("Result", listOf(BloodType.TypeParam("U"), arg(1)))
                        else -> null
                    }
                    "Map", "OrderedMap" -> return when (name) {
                        "len" -> BloodType.Builtin("u64")
                        "is_empty", "contains" -> BloodType.Builtin("bool")
                        "get" -> arg(1)
                        "lookup", "get_view", "get_cloned", "remove", "shift_remove" ->
                            BloodType.Builtin("Option", listOf(arg(1)))
                        "keys_view" -> BloodType.Slice(arg(0))
                        "items_view" -> BloodType.Slice(BloodType.Tuple(listOf(arg(0), arg(1))))
                        "insert", "clear" -> BloodType.Builtin("()")
                        else -> null
                    }
                    "Set" -> return when (name) {
                        "len" -> BloodType.Builtin("u64")
                        "is_empty", "contains", "insert", "remove" -> BloodType.Builtin("bool")
                        "items_view" -> BloodType.Slice(arg(0))
                        "clear" -> BloodType.Builtin("()")
                        else -> null
                    }
                    "Box" -> return when (name) {
                        "get", "view", "take" -> arg(0)
                        "set" -> BloodType.Builtin("()")
                        else -> null
                    }
                    "buf" -> return when (name) {
                        "len", "cap" -> BloodType.Builtin("u64")
                        "slice", "view" -> BloodType.Slice(arg(0))
                        "clear" -> BloodType.Builtin("()")
                        else -> null
                    }
                    "Shared", "Mutex", "Atomic" -> return when (name) {
                        "get", "load", "try_unwrap" -> arg(0)
                        "set", "store" -> BloodType.Builtin("()")
                        else -> null
                    }
                    "Bytes" -> return when (name) {
                        "len" -> BloodType.Builtin("u64")
                        "is_empty" -> BloodType.Builtin("bool")
                        "to_str" -> BloodType.Builtin("str")
                        "view_of", "view_span", "slice_mut" -> BloodType.Slice(BloodType.Builtin("u8"))
                        "push_byte", "push_str", "push_bytes", "clear" -> BloodType.Builtin("()")
                        "clone" -> owner
                        else -> null
                    }
                    "Chars" -> return when (name) {
                        "next" -> BloodType.Builtin("Option", listOf(BloodType.Builtin("char")))
                        else -> null
                    }
                    else -> {
                        return numericConversion(typeName, name) ?: when (name) {
                            "abs", "min", "max", "clamp" -> owner
                            "cmp", "eq" -> BloodType.Builtin("bool")
                            "to_str" -> BloodType.Builtin("str")
                            else -> null
                        }
                    }
                }
            }
            else -> return null
        }
    }

    private fun numericConversion(ownerName: String, name: String): BloodType? {
        if (!name.startsWith("to_")) return null
        val suffix = name.removePrefix("to_")
        val target = when (suffix) {
            "u8", "u16", "u32", "u64", "u128", "usize", "i8", "i16", "i32", "i64", "i128", "isize", "f32", "f64" -> suffix
            "str" -> "str"
            else -> return null
        }
        return BloodType.Builtin(target)
    }

    fun builtinStaticCallResult(owner: BloodType, name: String, argTypes: List<BloodType>): BloodType? {
        val typeName = when (owner) {
            is BloodType.Builtin -> owner.name
            else -> return null
        }
        val explicit = owner.arguments()
        fun withArgs(arity: Int, inferIndex: Int? = null): BloodType {
            if (explicit.size == arity) return BloodType.Builtin(typeName, explicit)
            if (inferIndex != null && argTypes.size > inferIndex) {
                return BloodType.Builtin(typeName, listOf(argTypes[inferIndex]))
            }
            val names = when (typeName) {
                "Map", "OrderedMap" -> listOf("K", "V")
                "Result" -> listOf("T", "E")
                else -> listOf("T")
            }
            return BloodType.Builtin(typeName, names.take(arity).map { BloodType.TypeParam(it) })
        }
        return when (typeName) {
            "Vec" -> when (name) {
                "new", "with_capacity", "from_*" -> withArgs(1)
                "default" -> withArgs(1)
                else -> null
            }
            "Map", "OrderedMap" -> when (name) {
                "new", "with_capacity", "default" -> withArgs(2)
                else -> null
            }
            "Set" -> when (name) {
                "new", "with_capacity", "default" -> withArgs(1)
                else -> null
            }
            "Box" -> when (name) {
                "new" -> withArgs(1, inferIndex = 0)
                "default" -> withArgs(1)
                else -> null
            }
            "Shared", "Mutex", "Atomic", "buf" -> when (name) {
                "new" -> if (name == "new" && typeName != "Mutex") withArgs(1, inferIndex = 0) else withArgs(1)
                "default" -> withArgs(1)
                else -> null
            }
            "Bytes" -> when {
                name == "new" || name == "with_capacity" -> BloodType.Builtin("Bytes")
                name == "of_str" -> BloodType.Builtin("Bytes")
                name == "from_vec" -> BloodType.Builtin("Bytes")
                else -> null
            }
            "String" -> when (name) {
                "new" -> BloodType.Builtin("String")
                "from_utf8" -> BloodType.Builtin("str")
                else -> null
            }
            "Option", "Result" -> null
            else -> when {
                name == "new" || name.startsWith("with_") || name.startsWith("from_") || name == "default" ->
                    BloodType.Builtin(typeName, explicit.ifEmpty { listOf(BloodType.TypeParam("T")) })
                else -> null
            }
        }
    }

    // ------------------------------------------------------------------
    // Pattern payload inference
    // ------------------------------------------------------------------

    /**
     * Infers the type bound by a pattern binder from a scrutinee type:
     * enum variant payloads (`.Some(v)`, `Shape.Pt(x, y)`), struct fields
     * (`Row { n }`, `Row { n: count }`) and prelude `Option`/`Result`.
     */
    fun patternBinderType(
        scrutineeType: BloodType?,
        patternItems: List<PsiElement>,
        binder: PsiElement,
    ): BloodType? {
        if (scrutineeType == null) return null
        val binderIdx = patternItems.indexOfFirst { it === binder }
        if (binderIdx < 0) return null

        // Explicit label `field: binder`.
        var explicitLabel: String? = null
        if (binderIdx >= 2 && patternItems[binderIdx - 1].node.elementType === T.COLON) {
            explicitLabel = identifierText(patternItems[binderIdx - 2])
        }
        // Variant / type name: the last reference before the binder.
        var variantName: String? = null
        for (i in 0 until binderIdx) {
            val el = patternItems[i]
            val type = el.node.elementType
            if (type === T.REFERENCE_EXPR) variantName = T.semanticName(el.text)
            if (type === T.CONTEXTUAL_KEYWORD && el.text == "is") variantName = null
        }
        val binderName = (binder as? BloodNamedElementImpl)?.semanticName ?: BloodMemberNames.nameOf(binder)
        val position = patternItems.subList(0, binderIdx).count { it.node.elementType === T.BINDER }

        val normalized = if (scrutineeType is BloodType.Resolved && scrutineeType.decl.kind === T.TYPE_ALIAS_DECL) {
            normalizeAlias(scrutineeType)
        } else {
            scrutineeType
        }

        if (normalized is BloodType.Resolved) {
            val decl = normalized.decl
            if (decl.kind === T.STRUCT_DECL) {
                val key = explicitLabel ?: binderName ?: return null
                val field = findField(decl, key) ?: return null
                return fieldTypeOf(decl, field, normalized.args)
            }
            if (decl.kind === T.ENUM_DECL && variantName != null) {
                val res = variantResolution(decl, normalized.args, variantName) ?: return null
                val info = (res.receiver as? BloodReceiver.Constructor)?.info ?: return null
                if (explicitLabel != null) return info.namedFieldTypes[explicitLabel]
                if (binderName != null && info.namedFieldTypes.containsKey(binderName)) {
                    return info.namedFieldTypes[binderName]
                }
                return info.payloadTypes.getOrNull(position)
            }
        }
        if (normalized is BloodType.Tuple) {
            if (explicitLabel != null) return null
            return normalized.elements.getOrNull(position)
        }
        if (normalized is BloodType.Builtin) {
            if (normalized.name == "Option") {
                if (variantName == null || variantName == "Some") {
                    if (explicitLabel != null && explicitLabel != "value") return null
                    return normalized.args.getOrNull(0) ?: BloodType.TypeParam("T")
                }
                return null
            }
            if (normalized.name == "Result") {
                val payload = when (variantName) {
                    "Ok" -> 0
                    "Err" -> 1
                    else -> return null
                }
                if (explicitLabel != null && explicitLabel != if (payload == 0) "value" else "error") return null
                return normalized.args.getOrNull(payload)
                    ?: BloodType.TypeParam(if (payload == 0) "T" else "E")
            }
        }
        return null
    }

    private fun identifierText(element: PsiElement): String? {
        if (element.node.elementType === T.IDENTIFIER) return T.semanticName(element.text)
        if (element.node.elementType === T.REFERENCE_EXPR) return T.semanticName(element.text)
        val leaf = BloodMemberNames.nameElement(element)
        return leaf?.text?.let { T.semanticName(it) } ?: BloodMemberNames.nameOf(element)
    }

    // ------------------------------------------------------------------
    // Shared helpers
    // ------------------------------------------------------------------

    private fun splitTopLevel(
        items: List<PsiElement>,
        start: Int,
        endExclusive: Int,
        closeType: IElementType,
        separatorType: IElementType,
    ): List<Pair<Int, Int>> {
        val result = ArrayList<Pair<Int, Int>>()
        var depthParen = 0
        var depthAngle = 0
        var depthBracket = 0
        var partStart = start
        var i = start
        while (i < endExclusive) {
            val type = items[i].node.elementType
            when (type) {
                T.LPAREN -> depthParen++
                T.RPAREN -> {
                    if (depthParen == 0 && depthAngle == 0 && depthBracket == 0) {
                        if (i > partStart) result.add(partStart to i)
                        return result
                    }
                    if (depthParen > 0) depthParen--
                }
                T.LBRACKET -> depthBracket++
                T.RBRACKET -> if (depthBracket > 0) depthBracket--
                T.LT -> depthAngle++
                T.GT -> if (depthAngle > 0) depthAngle--
                T.SHR -> depthAngle = (depthAngle - 2).coerceAtLeast(0)
                else -> {}
            }
            if (type === separatorType && depthParen == 0 && depthAngle == 0 && depthBracket == 0) {
                if (i > partStart) result.add(partStart to i)
                partStart = i + 1
            }
            i++
        }
        if (endExclusive > partStart) result.add(partStart to endExclusive)
        return result
    }

    companion object {
        private val STATIC_CONSTRUCTOR_NAMES: Set<String> = setOf(
            "new", "with_capacity", "default", "open", "from_str", "from_vec", "of_str", "with_prefix",
        )
        private val BUILTIN_WITH_STATIC_CONSTRUCTORS: Set<String> = setOf(
            "Vec", "Map", "OrderedMap", "Set", "Box", "buf", "Shared", "Mutex", "Atomic",
            "Bytes", "String", "Cursor", "TempDir", "OsPath", "Channel", "Sink", "Chars",
        )
    }
}
