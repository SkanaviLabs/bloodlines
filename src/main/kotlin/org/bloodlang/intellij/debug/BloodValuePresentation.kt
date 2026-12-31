// Copyright 2026 Stanislav Yurin, AI Security Engineering LLC d/b/a Skanavi
// SPDX-License-Identifier: Apache-2.0

package org.bloodlang.intellij.debug

import com.intellij.platform.dap.DapInlineValueLocator
import com.intellij.platform.dap.DapSessionExecutor
import com.intellij.platform.dap.DapVariable
import com.intellij.platform.dap.xdebugger.AbstractDapXValue
import com.intellij.platform.dap.xdebugger.DapXDebuggerPresentationFactory
import com.intellij.platform.dap.xdebugger.DefaultDapXDebuggerPresentationFactory
import com.intellij.xdebugger.frame.XNamedValue
import com.intellij.xdebugger.frame.presentation.XRegularValuePresentation
import com.intellij.xdebugger.frame.presentation.XValuePresentation
import javax.swing.Icon

/** Shows variables with the type names of Blood. LLDB treats the program as C++. */
internal class BloodPresentationFactory(locator: DapInlineValueLocator?) : DefaultDapXDebuggerPresentationFactory(locator) {
    override fun createValue(executor: DapSessionExecutor, variable: DapVariable, icon: Icon?): XNamedValue =
        BloodValue(this, executor, variable, icon)
}

private class BloodValue(factory: DapXDebuggerPresentationFactory, executor: DapSessionExecutor, variable: DapVariable, icon: Icon?) :
    AbstractDapXValue(factory, executor, variable, icon) {

    override fun createValuePresentation(variable: DapVariable, isStructured: Boolean, isLazy: Boolean): XValuePresentation {
        val type = variable.type
        val name = type?.let(BloodTypeNames::of)
        // LLDB shows a value that it cannot read as its type and address.
        val value = if (type != null && name != null && variable.value.startsWith("$type @ ")) name + variable.value.removePrefix(type) else variable.value
        return if (isStructured && !isLazy && value.isEmpty()) XRegularValuePresentation("", name, "") else XRegularValuePresentation(value, name)
    }
}

internal object BloodTypeNames {

    private val NUMBERS = mapOf(
        "char" to "i8", "signed char" to "i8", "unsigned char" to "u8",
        "short" to "i16", "unsigned short" to "u16",
        "int" to "i32", "unsigned int" to "u32",
        "long" to "i64", "unsigned long" to "u64", "long long" to "i64", "unsigned long long" to "u64",
        "float" to "f32", "double" to "f64",
    )

    /** `unsigned long` gives `u64`, and `Option_Vec_Str`, the name in the debug information, gives `Option<Vec<str>>`. */
    fun of(type: String): String = NUMBERS[type] ?: generic(type)

    /** Only types with one parameter: in `Map_a_b` nothing says where a parameter ends. */
    private fun generic(type: String): String {
        for (owner in listOf("Vec", "Option")) {
            val parameter = type.removePrefix("${owner}_")
            if (parameter != type && parameter.isNotEmpty()) return "$owner<${if (parameter == "Str") "str" else generic(parameter)}>"
        }
        return type
    }
}
