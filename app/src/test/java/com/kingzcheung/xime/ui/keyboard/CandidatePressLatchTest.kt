package com.kingzcheung.xime.ui.keyboard

import org.junit.Assert.*
import org.junit.Test

class CandidatePressLatchTest {
    private fun frame(owner: Int, words: List<String>, callbacks: CandidateBarCallbacks = CandidateBarCallbacks({})) =
        CandidatePressFrame(CandidateBarState.ChineseCandidates(words, inputText = "ni"), callbacks, owner)

    @Test fun associationReplacementCancelsOnlyThePressThatSpansIt() {
        val taps = mutableListOf<String>()
        fun row(word: String) = CandidatePressFrame(CandidateBarState.AssociationOnly(listOf(word)),
            CandidateBarCallbacks({}, onAssociationSelect = { taps += word }), 1)
        val old = row("上午")
        val next = row("下午")
        val latch = CandidatePressLatch()
        latch.draw(old, 100L)
        latch.press(old, 120L)
        latch.action(next) { it.onAssociationSelect?.invoke(0) }
        latch.release()
        assertTrue(taps.isEmpty())
        // A fresh press may arrive before Compose performs the next draw.
        latch.press(next, 150L)
        latch.action(next) { it.onAssociationSelect?.invoke(0) }
        latch.release()
        assertEquals(listOf("下午"), taps)
    }

    @Test fun aDifferentEditorCannotReceiveTheOldPress() {
        val selected = mutableListOf<Int>()
        val old = frame(1, listOf("你"), CandidateBarCallbacks({ selected += it }))
        val next = frame(2, listOf("你"), CandidateBarCallbacks({ selected += it }))
        val latch = CandidatePressLatch().apply { draw(old, 1L); press(old) }
        assertSame(next, latch.shown(next))
        latch.select(next, 0)
        assertTrue(selected.isEmpty())
    }

    @Test fun delayedDownUsesTheMenuVisibleAtTheEventTime() {
        val old = frame(1, listOf("你", "泥"))
        val next = frame(1, listOf("泥", "你"))
        val latch = CandidatePressLatch()
        latch.draw(old, 100)
        latch.draw(next, 120)
        latch.draw(next.copy(), 125)
        latch.press(next, 118)
        assertSame(old, latch.shown(next))
        latch.release()
        latch.press(next, 122)
        assertEquals(next, latch.shown(next))
        latch.release()
        var tapped = false
        val otherEditor = frame(2, listOf("你"), CandidateBarCallbacks({ tapped = true }))
        latch.draw(otherEditor, 130)
        latch.press(otherEditor, 128)
        assertSame(otherEditor, latch.shown(otherEditor))
        latch.select(otherEditor, 0)
        assertFalse(tapped)
        latch.release()
        latch.press(otherEditor, 131)
        latch.select(otherEditor, 0)
        assertTrue(tapped)
    }

    @Test fun sourceAwareSelectionRetainsTheOldFrameWhenItsWordMovesOffScreen() {
        val sources = mutableListOf<String>()
        val old = frame(1, listOf("你"), CandidateBarCallbacks({}, onCandidatePressSelect = { sources += "old:$it" }))
        val next = frame(1, listOf("泥"), CandidateBarCallbacks({ sources += "new:$it" }))
        val latch = CandidatePressLatch().apply { draw(old, 1L); press(old) }
        assertSame(old, latch.shown(next))
        latch.select(next, 0)
        assertEquals(listOf("old:0"), sources)
        latch.release()
        assertSame(next, latch.shown(next))
    }

    @Test fun fallbackNeverGuessesBetweenDuplicateWords() {
        val selected = mutableListOf<Int>()
        val old = frame(1, listOf("你"))
        val next = frame(1, listOf("你", "你"), CandidateBarCallbacks({ selected += it }))
        val latch = CandidatePressLatch().apply { draw(old, 1L); press(old) }
        latch.select(next, 0)
        assertTrue(selected.isEmpty())
    }

    @Test fun expandedPressUsesTheDrawnRowAndItsGlobalCallbackAcrossReflow() {
        val selected = mutableListOf<String>()
        fun page(code: String, word: String) = PagePressFrame(code, listOf(CandidateEntry(word, globalIndex = 9)),
            CandidatePageCallbacks(onCandidateSelect = { selected += word + ":" + it.text }))
        val drawn = page("dian", "点")
        val next = page("dian", "电")
        val latch = PagePressLatch()
        latch.draw(drawn, 1L)
        latch.press(next)
        assertSame(drawn, latch.shown(next))
        latch.select(next, next.entries.first())
        assertEquals(listOf("点:点"), selected)
        latch.release()
        assertSame(next, latch.shown(next))
    }

    @Test fun onlyShortTapsWithAnEngineSnapshotCanFollowAppendedKeys() {
        val received = mutableListOf<Int>()
        val old = frame(1, listOf("你"), CandidateBarCallbacks({}, onCandidatePressSelect = { received += it }))
        val next = old.copy(state = CandidateBarState.ChineseCandidates(listOf("你好", "你"), inputText = "nih"))
        val different = next.copy(state = CandidateBarState.ChineseCandidates(listOf("你"), inputText = "na"))
        val latch = CandidatePressLatch().apply { draw(old, 1L); press(old) }
        assertSame(old, latch.shown(next))
        latch.action(next) { fail("long press must not follow appended letters") }
        latch.select(next, 0)
        latch.select(different, 0)
        latch.select(next.copy(owner = 2), 0)
        assertEquals(listOf(0), received)
        assertFalse(frame(1, listOf("你")).mayTap(next))

        val row = CandidateEntry("你", globalIndex = 8)
        val drawn = PagePressFrame(PageSelectionOwner(listOf(1), "ni"), listOf(row),
            CandidatePageCallbacks(onCandidateSelect = { received += it.globalIndex },
                onCandidateLongPress = { fail("stale long press") }))
        val grid = PagePressLatch().apply { draw(drawn, 1L); press(drawn) }
        val continued = drawn.copy(owner = PageSelectionOwner(listOf(1), "nih"))
        assertSame(drawn, grid.shown(continued))
        grid.select(continued, row, longPress = true)
        grid.select(continued, row)
        grid.select(continued.copy(owner = PageSelectionOwner(listOf(2), "nih")), row)
        assertEquals(listOf(0, 8), received)
    }

    @Test fun expandedPressIsCancelledOnNewInputAndReleaseResetsIt() {
        val selected = mutableListOf<String>()
        val callbacks = CandidatePageCallbacks(onCandidateSelect = { selected += it.text })
        val old = PagePressFrame("dian", listOf(CandidateEntry("点", globalIndex = 9)), callbacks)
        val next = PagePressFrame("dianw", listOf(CandidateEntry("电玩", globalIndex = 9)), callbacks)
        val latch = PagePressLatch()
        latch.press(old)
        assertSame(next, latch.shown(next))
        latch.select(next, next.entries.first())
        assertTrue(selected.isEmpty())
        latch.release()
        latch.select(next, next.entries.first())
        assertEquals(listOf("电玩"), selected)
    }
}
