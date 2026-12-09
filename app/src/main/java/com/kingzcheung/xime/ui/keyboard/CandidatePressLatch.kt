package com.kingzcheung.xime.ui.keyboard

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.changedToDownIgnoreConsumed
import androidx.compose.ui.input.pointer.pointerInput

internal data class CandidatePressFrame(
    val state: CandidateBarState,
    val callbacks: CandidateBarCallbacks,
    val owner: Any?,
) {
    private val input: Any get() = when (state) {
        is CandidateBarState.ChineseCandidates -> state.inputText.takeIf(String::isNotEmpty)?.let { "chinese" to it } ?: state
        is CandidateBarState.EnglishCandidates -> "english" to state.pendingText
        else -> state
    }
    fun compatible(other: CandidatePressFrame): Boolean = owner == other.owner && input == other.input
}

/** Retain the frame actually drawn at ACTION_DOWN, including its source-aware callbacks. */
internal class CandidatePressLatch {
    var drawn: CandidatePressFrame? = null
    private var held by mutableStateOf<CandidatePressFrame?>(null)

    fun press(current: CandidatePressFrame) { if (held == null) held = drawn ?: current }
    fun release() { held = null }
    fun shown(current: CandidatePressFrame): CandidatePressFrame = held?.takeIf { it.compatible(current) } ?: current

    fun select(current: CandidatePressFrame, index: Int) {
        val captured = held ?: return current.callbacks.onCandidateSelect(index)
        if (!captured.compatible(current)) return
        captured.callbacks.onCandidatePressSelect?.let { it(index); return }
        val old = rows(captured.state) ?: return
        val next = rows(current.state) ?: return
        val word = old.first.getOrNull(index) ?: return
        val reading = old.second.getOrNull(index).orEmpty()
        val relocated = next.first.indices.singleOrNull {
            next.first[it] == word && next.second.getOrNull(it).orEmpty() == reading
        } ?: return
        current.callbacks.onCandidateSelect(relocated)
    }

    fun action(current: CandidatePressFrame, action: (CandidateBarCallbacks) -> Unit) {
        val captured = held
        if (captured == null) action(current.callbacks)
        else if (captured.compatible(current)) action(captured.callbacks)
    }

    private fun rows(state: CandidateBarState): Pair<List<String>, List<String>>? = when (state) {
        is CandidateBarState.ChineseCandidates -> state.candidates to state.comments
        is CandidateBarState.EnglishCandidates -> state.candidates to state.comments
        is CandidateBarState.ClipboardDisplay -> state.candidates to emptyList()
        else -> null
    }
}

internal fun Modifier.candidatePressLatch(latch: CandidatePressLatch, current: () -> CandidatePressFrame): Modifier =
    pointerInput(latch) {
        try {
            awaitPointerEventScope {
                while (true) {
                    val down = awaitPointerEvent(PointerEventPass.Initial)
                    if (down.changes.any { it.changedToDownIgnoreConsumed() }) latch.press(current())
                    // Child click handlers consume ACTION_UP in Main. Release the saved frame afterwards.
                    val finished = awaitPointerEvent(PointerEventPass.Final)
                    if (finished.changes.none { it.pressed }) latch.release()
                }
            }
        } finally { latch.release() }
    }
