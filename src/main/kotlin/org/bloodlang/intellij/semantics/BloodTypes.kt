package org.bloodlang.intellij.semantics

import com.intellij.psi.PsiElement
import org.bloodlang.intellij.psi.BloodFile
import org.bloodlang.intellij.psi.BloodNamedElementImpl

/**
 * Semantic type model used for native Blood value/member inference.
 *
 * The model is deliberately small: it tracks the type's declaration (when it
 * has one in the project), generic arguments, and the handful of prelude /
 * primitive shapes the rest of the language is built from. It is not a type
 * checker; unknown or ambiguous types degrade to [Unknown] or `null` rather
 * than guessing.
 */
sealed class BloodType {
    object Unknown : BloodType()

    /** A type declared in the project (struct, enum, trait, service, layer, bundle or type alias). */
    data class Resolved(
        val decl: BloodNamedElementImpl,
        val args: List<BloodType> = emptyList(),
    ) : BloodType()

    /** A primitive or prelude type such as `u64`, `str`, `Vec<u64>`, `Option<T>`, `std.Ordering`. */
    data class Builtin(
        val name: String,
        val args: List<BloodType> = emptyList(),
    ) : BloodType()

    data class Tuple(val elements: List<BloodType>) : BloodType()
    data class Slice(val element: BloodType) : BloodType()
    data class Array(val element: BloodType, val size: String? = null) : BloodType()
    data class Function(val params: List<BloodType>, val ret: BloodType) : BloodType()

    /** A generic parameter (`T`) that could not be substituted in this context. */
    data class TypeParam(val name: String) : BloodType()

    fun arguments(): List<BloodType> = when (this) {
        is Resolved -> args
        is Builtin -> args
        else -> emptyList()
    }

    fun displayName(): String = when (this) {
        Unknown -> "?"
        is Resolved -> {
            val base = decl.semanticName ?: "?"
            if (args.isEmpty()) base else "$base<${args.joinToString(", ") { it.displayName() }}>"
        }
        is Builtin -> if (args.isEmpty()) name else "$name<${args.joinToString(", ") { it.displayName() }}>"
        is Tuple -> "(${elements.joinToString(", ") { it.displayName() }})"
        is Slice -> "[${element.displayName()}]"
        is Array -> "[${element.displayName()}; ${size ?: "?"}]"
        is Function -> "(${params.joinToString(", ") { it.displayName() }}) -> ${ret.displayName()}"
        is TypeParam -> name
    }

    fun substitute(bindings: Map<String, BloodType>): BloodType = when (this) {
        Unknown -> this
        is TypeParam -> bindings[name] ?: this
        is Resolved -> if (args.isEmpty()) this else Resolved(decl, args.map { it.substitute(bindings) })
        is Builtin -> if (args.isEmpty()) this else Builtin(name, args.map { it.substitute(bindings) })
        is Tuple -> Tuple(elements.map { it.substitute(bindings) })
        is Slice -> Slice(element.substitute(bindings))
        is Array -> Array(element.substitute(bindings), size)
        is Function -> Function(params.map { it.substitute(bindings) }, ret.substitute(bindings))
    }

    fun withArguments(newArgs: List<BloodType>): BloodType = when (this) {
        is Resolved -> Resolved(decl, newArgs)
        is Builtin -> Builtin(name, newArgs)
        else -> this
    }
}

/**
 * The semantic shape of an expression as seen by member resolution:
 *
 *  * [Value] — a runtime value of a type (`p`, `make_point()`, `p.x`),
 *  * [TypeQualifier] — a type name used as a qualifier (`Shape`, `shop.Line`, `Self`),
 *  * [FunctionValue] — a function/operation/companion reference (before or after a call),
 *  * [Constructor] — an enum variant reference (before or after construction),
 *  * [BuiltinFunction] — a prelude companion function with no project PSI declaration.
 */
sealed class BloodReceiver {
    data class Value(val type: BloodType) : BloodReceiver()
    data class TypeQualifier(val type: BloodType) : BloodReceiver()
    data class FunctionValue(val callable: BloodCallable) : BloodReceiver()
    data class Constructor(val info: BloodConstructorInfo) : BloodReceiver()
    data class BuiltinFunction(val ownerType: BloodType, val name: String) : BloodReceiver()
}

/** Converts an expression receiver to its value type when used in value position. */
fun BloodReceiver.asValueType(): BloodType? = when (this) {
    is BloodReceiver.Value -> type
    is BloodReceiver.Constructor -> info.constructedType(emptyList())
    is BloodReceiver.BuiltinFunction -> null
    is BloodReceiver.FunctionValue -> null
    is BloodReceiver.TypeQualifier -> null
}

/**
 * A callable operation: a top-level function/companion or a trait/service/
 * layer/impl operation. The signature is parsed lazily from [declaration]
 * with [fixedEnv] already applied (generic owner/impl substitution).
 */
class BloodCallable(
    val declaration: PsiElement,
    val file: BloodFile,
    val ownerType: BloodType? = null,
    val fixedEnv: Map<String, BloodType> = emptyMap(),
    /** The receiver type when this callable was reached through a value receiver. */
    val receiverType: BloodType? = null,
    /** True when the first declared parameter is the explicit value receiver (companion methods). */
    val dropFirstParam: Boolean = false,
)

/**
 * Information about a (possibly generic) enum variant used as a constructor or
 * unit value. `Option`/`Result` are represented without PSI declarations when
 * no project declaration is found.
 */
class BloodConstructorInfo(
    val target: PsiElement?,
    val variantName: String,
    val enumDecl: BloodNamedElementImpl?,
    val enumBuiltinName: String?,
    val enumType: BloodType,
    val genericParamNames: List<String>,
    val payloadTypes: List<BloodType>,
    val namedFieldTypes: Map<String, BloodType>,
    val qualifierArgs: List<BloodType>,
) {
    /**
     * The variant's value type after construction. Generic parameters are
     * filled from the qualifier (`Option<u64>.None`), the arguments
     * (`Option.Some(1)`, `Shape.Pt(1, 2)`), or left as type parameters.
     */
    fun constructedType(argTypes: List<BloodType>): BloodType {
        if (genericParamNames.isEmpty()) return enumType.withArguments(emptyList())
        val env = HashMap<String, BloodType>()
        if (qualifierArgs.size == genericParamNames.size) {
            for (i in genericParamNames.indices) env[genericParamNames[i]] = qualifierArgs[i]
        }
        for (i in payloadTypes.indices) {
            if (i >= argTypes.size) break
            BloodTypeUnify.unify(payloadTypes[i], argTypes[i], env, genericParamNames.toSet())
        }
        val args = genericParamNames.map { env[it] ?: BloodType.TypeParam(it) }
        return enumType.withArguments(args)
    }

    fun constructedTypeWithFields(fieldTypes: Map<String, BloodType>): BloodType {
        if (genericParamNames.isEmpty()) return enumType.withArguments(emptyList())
        val env = HashMap<String, BloodType>()
        if (qualifierArgs.size == genericParamNames.size) {
            for (i in genericParamNames.indices) env[genericParamNames[i]] = qualifierArgs[i]
        }
        for ((field, actual) in fieldTypes) {
            val expected = namedFieldTypes[field] ?: continue
            BloodTypeUnify.unify(expected, actual, env, genericParamNames.toSet())
        }
        val args = genericParamNames.map { env[it] ?: BloodType.TypeParam(it) }
        return enumType.withArguments(args)
    }
}

enum class BloodMemberKind {
    FIELD, VARIANT, OP, COMPANION, LAYER, CONST, BUILTIN, UNKNOWN
}

/**
 * Result of resolving a member on a receiver. [target] is the PSI declaration
 * to navigate/rename to (or `null` for a builtin/prelude member with no PSI),
 * [receiver] is the semantic shape of the member expression used for further
 * inference (a field value, method function, variant constructor, ...).
 */
class BloodMemberResolution(
    val target: PsiElement?,
    val receiver: BloodReceiver?,
    val kind: BloodMemberKind = BloodMemberKind.UNKNOWN,
)

/**
 * Simple structural unification for generic parameter inference. Only binds
 * parameters listed in [bindable]; anything else is left untouched.
 */
internal object BloodTypeUnify {
    fun unify(pattern: BloodType, actual: BloodType, env: MutableMap<String, BloodType>, bindable: Set<String>) {
        if (actual == BloodType.Unknown) return
        when (pattern) {
            is BloodType.TypeParam -> {
                if (pattern.name !in bindable) return
                val existing = env[pattern.name]
                if (existing == null || existing == BloodType.Unknown || existing is BloodType.TypeParam) {
                    env[pattern.name] = actual
                }
            }
            is BloodType.Resolved -> {
                if (actual is BloodType.Resolved && actual.decl === pattern.decl) {
                    unifyLists(pattern.args, actual.args, env, bindable)
                } else if (pattern.args.isNotEmpty() && actual.arguments().isNotEmpty()) {
                    unifyLists(pattern.args, actual.arguments(), env, bindable)
                }
            }
            is BloodType.Builtin -> {
                val other = actual as? BloodType.Builtin ?: return
                if (other.name != pattern.name) return
                unifyLists(pattern.args, other.args, env, bindable)
            }
            is BloodType.Tuple -> {
                val other = actual as? BloodType.Tuple ?: return
                unifyLists(pattern.elements, other.elements, env, bindable)
            }
            is BloodType.Slice -> {
                val other = (actual as? BloodType.Slice)?.element
                    ?: (actual as? BloodType.Builtin)?.takeIf { it.name == "Vec" || it.name == "buf" }?.args?.firstOrNull()
                if (other != null) unify(pattern.element, other, env, bindable)
            }
            is BloodType.Array -> {
                val other = (actual as? BloodType.Array)?.element
                    ?: (actual as? BloodType.Slice)?.element
                    ?: (actual as? BloodType.Builtin)?.takeIf { it.name == "Vec" }?.args?.firstOrNull()
                if (other != null) unify(pattern.element, other, env, bindable)
            }
            is BloodType.Function -> {
                val other = actual as? BloodType.Function ?: return
                unifyLists(pattern.params, other.params, env, bindable)
                unify(pattern.ret, other.ret, env, bindable)
            }
            BloodType.Unknown -> {}
        }
    }

    private fun unifyLists(
        patterns: List<BloodType>,
        actuals: List<BloodType>,
        env: MutableMap<String, BloodType>,
        bindable: Set<String>,
    ) {
        val n = minOf(patterns.size, actuals.size)
        for (i in 0 until n) unify(patterns[i], actuals[i], env, bindable)
    }
}
