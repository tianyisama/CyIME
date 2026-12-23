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

// Android may deliver DOWN after the next draw. Keep one earlier menu for
// that short interval. Animation-only draws must not replace its timestamp.
private class DrawnMenus<T : Any>(val same: (T, T) -> Boolean, val compatible: (T, T) -> Boolean) {
    private var previous: T? = null
    private var previousAt = 0L
    private var current: T? = null
    private var currentAt = 0L

    fun draw(menu: T, now: Long) {
        val last = current
        if (last == null || !same(last, menu)) {
            previous = last?.takeIf { compatible(it, menu) }
            previousAt = currentAt
            currentAt = now
        }
        current = menu
    }

    var cancelled = false
        private set

    fun at(down: Long): T? {
        if (previousAt != 0L && down < currentAt && currentAt - down <= 100) {
            // The old editor is gone, or two different menus have already been drawn.
            // Do not reinterpret a queued press as a tap in the new menu.
            if (previous == null || down < previousAt) cancelled = true
            return previous
        }
        return current
    }
    fun release() { cancelled = false }
}

/** Retain the frame actually drawn at ACTION_DOWN, including its source-aware callbacks. */
internal class CandidatePressLatch {
    private val menus = DrawnMenus<CandidatePressFrame>(
        { a, b -> a.owner == b.owner && (a.state === b.state || a.state == b.state) },
        { a, b -> a.compatible(b) })
    fun draw(frame: CandidatePressFrame, time: Long) = menus.draw(frame, time)
    private var held by mutableStateOf<CandidatePressFrame?>(null)

    fun press(current: CandidatePressFrame, time: Long = Long.MAX_VALUE) {
        if (held == null) held = menus.at(time) ?: current
    }
    fun release() { held = null; menus.release() }
    fun shown(current: CandidatePressFrame): CandidatePressFrame = held?.takeIf { it.compatible(current) } ?: current

    fun select(current: CandidatePressFrame, index: Int) {
        if (menus.cancelled) return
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
        if (menus.cancelled) return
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
    candidatePressEvents(latch, { latch.press(current(), it) }, latch::release)

internal fun Modifier.candidatePressEvents(key: Any, press: (Long) -> Unit, release: () -> Unit): Modifier =
    pointerInput(key) {
        try {
            awaitPointerEventScope {
                while (true) {
                    val down = awaitPointerEvent(PointerEventPass.Initial)
                    down.changes.firstOrNull { it.changedToDownIgnoreConsumed() }?.let { press(it.uptimeMillis) }
                    // Child click handlers consume ACTION_UP in Main. Release the saved frame afterwards.
                    val finished = awaitPointerEvent(PointerEventPass.Final)
                    if (finished.changes.none { it.pressed }) release()
                }
            }
        } finally { release() }
    }

// The expanded grid can reflow while the user's finger is down. Hold both its
// entries and their selection source, independent of the rows' lazy-list keys.
internal data class PagePressFrame(
    val owner: Any?,
    val entries: List<CandidateEntry>,
    val callbacks: CandidatePageCallbacks,
)

internal class PagePressLatch {
    private val menus = DrawnMenus<PagePressFrame>(
        { a, b -> a.owner == b.owner && (a.entries === b.entries || a.entries == b.entries) },
        { a, b -> a.owner == b.owner })
    fun draw(frame: PagePressFrame, time: Long) = menus.draw(frame, time)
    private var held by mutableStateOf<PagePressFrame?>(null)

    fun press(current: PagePressFrame, time: Long = Long.MAX_VALUE) {
        if (held == null) held = menus.at(time) ?: current
    }
    fun release() { held = null; menus.release() }
    fun shown(current: PagePressFrame): PagePressFrame = held?.takeIf { it.owner == current.owner } ?: current

    fun select(current: PagePressFrame, entry: CandidateEntry, longPress: Boolean = false) {
        if (menus.cancelled) return
        val source = held ?: current
        if (source.owner != current.owner) return
        val pressed = if (source === current) entry else
            source.entries.singleOrNull { it.globalIndex == entry.globalIndex } ?: return
        if (longPress) source.callbacks.onCandidateLongPress?.invoke(pressed)
        else source.callbacks.onCandidateSelect(pressed)
    }
}
