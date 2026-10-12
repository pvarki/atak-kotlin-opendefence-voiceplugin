// SPDX-License-Identifier: Apache-2.0
package fi.opendefence.atak.voice

import android.util.Log

/**
 * Runs [block], and logs and swallows anything it throws: plugin code runs in ATAK's process, where a throwable
 * escaping a posted task or a callback takes ATAK down. The log names [what] and the throwable's type only; a
 * message may carry identity details.
 */
internal inline fun guarded(
    what: String,
    block: () -> Unit,
) {
    try {
        block()
    } catch (e: Throwable) {
        Log.e(TAG, "$what failed: ${e.javaClass.simpleName}")
    }
}

/**
 * A Runnable that runs [block] [guarded], for a Handler or an executor: an object, not a SAM lambda, which release
 * builds break.
 */
internal fun guardedTask(
    what: String,
    block: () -> Unit,
): Runnable =
    object : Runnable {
        override fun run() = guarded(what, block)
    }
