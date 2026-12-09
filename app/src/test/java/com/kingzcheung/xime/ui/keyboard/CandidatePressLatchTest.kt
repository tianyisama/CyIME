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
        val latch = CandidatePressLatch().apply { drawn = old; press(old) }
        assertSame(next, latch.shown(next))
        latch.select(next, 0)
        assertTrue(selected.isEmpty())
    }

    @Test fun sourceAwareSelectionRetainsTheOldFrameWhenItsWordMovesOffScreen() {
        val sources = mutableListOf<String>()
        val old = frame(1, listOf("你"), CandidateBarCallbacks({}, onCandidatePressSelect = { sources += "old:$it" }))
        val next = frame(1, listOf("泥"), CandidateBarCallbacks({ sources += "new:$it" }))
        val latch = CandidatePressLatch().apply { drawn = old; press(old) }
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
        val latch = CandidatePressLatch().apply { drawn = old; press(old) }
        latch.select(next, 0)
        assertTrue(selected.isEmpty())
    }
}
