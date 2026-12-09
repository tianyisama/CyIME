package com.kingzcheung.xime.model

import kotlinx.coroutines.withTimeoutOrNull

/** Wait only for this menu's scoring; input processing and the visible previous frame remain free. */
internal suspend fun <T> awaitContextRefinement(
    timeoutMs: Long,
    completionVersion: () -> Long,
    awaitCompletion: suspend (Long) -> Unit,
    state: suspend () -> Int,
    finish: suspend (suppressLateResult: Boolean) -> T?,
): T? {
    val completed = withTimeoutOrNull(timeoutMs) {
        while (true) {
            val observed = completionVersion()
            when (state()) {
                -1 -> return@withTimeoutOrNull false
                1 -> awaitCompletion(observed)
                else -> return@withTimeoutOrNull true
            }
        }
        @Suppress("UNREACHABLE_CODE")
        false
    }
    if (completed == false) return null
    return finish(completed == null)
}
