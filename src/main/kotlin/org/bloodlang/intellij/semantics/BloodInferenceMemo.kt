// Copyright 2026 Stanislav Yurin, AI Security Engineering LLC d/b/a Skanavi Labs
// SPDX-License-Identifier: Apache-2.0

package org.bloodlang.intellij.semantics

import com.intellij.openapi.progress.ProgressManager
import com.intellij.psi.PsiElement

/**
 * Tracks the computations in progress across all memo tables of a session.
 *
 * Re-entering a computation yields the table's cycle value instead of recursing.
 * Everything computed between the re-entered computation and the re-entry has seen
 * that placeholder, so it is returned but not cached; asked for on its own later,
 * it may have a complete answer.
 */
internal class BloodInferenceGuard {
    private var depth = 0

    /** Depth of the outermost computation whose placeholder the current one has seen. */
    private var lowestReentry = Int.MAX_VALUE

    inner class Memo<V>(private val onCycle: V) {
        private val results = HashMap<PsiElement, V>()
        private val active = HashMap<PsiElement, Int>()

        fun isCached(key: PsiElement): Boolean = results.containsKey(key)

        fun get(key: PsiElement, compute: () -> V): V {
            if (results.containsKey(key)) return results.getValue(key)
            active[key]?.let {
                lowestReentry = minOf(lowestReentry, it)
                return onCycle
            }
            ProgressManager.checkCanceled()
            val outerReentry = lowestReentry
            val level = depth++
            lowestReentry = Int.MAX_VALUE
            active[key] = level
            try {
                val result = compute()
                if (lowestReentry >= level) {
                    results[key] = result
                    lowestReentry = outerReentry
                } else {
                    lowestReentry = minOf(outerReentry, lowestReentry)
                }
                return result
            } finally {
                active.remove(key)
                depth--
            }
        }
    }
}
