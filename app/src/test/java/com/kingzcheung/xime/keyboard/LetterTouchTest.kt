package com.kingzcheung.xime.keyboard

import org.junit.Assert.*
import org.junit.Test

class LetterTouchTest {
    private val keys = listOf("qwertyuiop", "asdfghjkl", "zxcvbnm").flatMapIndexed { row, chars ->
        chars.mapIndexed { col, c -> c to LetterKeyRect(col * 40f + listOf(0f, 20f, 60f)[row], row * 60f, 40f, 60f) }
    }.toMap()

    @Test fun physicalLayoutDeterminesTheNeighborAndAmbiguousTouchesStayNeutral() {
        fun hint(x: Float, y: Float = .5f, layout: Map<Char, LetterKeyRect> = keys) =
            LetterTouch.resolve(layout, 's', x, y)?.hint
        assertEquals('a', hint(.03f))
        assertEquals('d', hint(.97f))
        assertEquals(LetterTouch.CENTER, hint(.5f))
        assertEquals(LetterTouch.NEUTRAL, hint(.8f))
        assertEquals(LetterTouch.NEUTRAL, hint(.5f, .01f))
        assertEquals('q', hint(.03f, layout = keys + ('q' to keys.getValue('a')) + ('a' to keys.getValue('q'))))
        assertEquals(LetterTouch.NEUTRAL, hint(.03f, layout = keys + ('a' to LetterKeyRect(-120f, 60f, 40f, 60f))))
        assertNull(hint(.03f, layout = keys - 'a'))
        assertNull(hint(Float.NaN))
    }

    @Test fun overlappingTapsAndCancellationDoNotLeakTheirHints() {
        val first = LetterTouch('s', 'a')
        val next = LetterTouch('d', 'x')
        LetterTouch.dispatch(first) {
            assertNull(LetterTouch.forKey("d"))
            LetterTouch.dispatch(next) { assertEquals(next, LetterTouch.forKey("d")) }
            assertEquals(first, LetterTouch.forKey("s"))
        }
        assertThrows(IllegalStateException::class.java) { LetterTouch.dispatch(first) { error("cancel") } }
        assertNull(LetterTouch.forKey("s"))
    }

    @Test fun editingAndSpeculationReuseOnlyTheUnchangedPrefix() {
        val trace = LetterTouchTrace()
        assertEquals("...a", trace.append("nih", LetterTouch('s', 'a')))
        assertEquals("...a+", trace.append("nihs", LetterTouch('o', '+')))
        assertEquals("...d", trace.append("nih", LetterTouch('s', 'd')))
        assertEquals("....+", trace.append("nixs", LetterTouch('o', '+')))
        assertEquals("+", trace.append("", LetterTouch('a', '+')))
        assertEquals("", trace.append("a'bc", LetterTouch('s', 'a')))
        assertEquals("", trace.append("a".repeat(80), LetterTouch('s', 'a')))
    }
}
