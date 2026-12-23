package com.kingzcheung.xime.ui.keyboard

import org.junit.Assert.*
import org.junit.Test

class CandidatePressLatchTest {
    private fun frame(owner: Int, words: List<String>, callbacks: CandidateBarCallbacks = CandidateBarCallbacks({})) =
        CandidatePressFrame(CandidateBarState.ChineseCandidates(words, inputText = "ni"), callbacks, owner)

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
