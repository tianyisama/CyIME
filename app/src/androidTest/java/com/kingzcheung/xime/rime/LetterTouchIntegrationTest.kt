package com.kingzcheung.xime.rime

import androidx.test.platform.app.InstrumentationRegistry
import com.kingzcheung.xime.keyboard.LetterKeyRect
import com.kingzcheung.xime.keyboard.LetterKeyContext
import com.kingzcheung.xime.keyboard.LetterTouch
import com.kingzcheung.xime.keyboard.encodeLetterNeighbors
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

class LetterTouchIntegrationTest {
    @Test fun edgeEvidenceOnlySupportsTheIndicatedCorrectionAndSurvivesSpeculation() {
        val app = InstrumentationRegistry.getInstrumentation().targetContext
        assertTrue(runBlocking { RimeConfigHelper.prepareEngine(app) })
        val engine = RimeEngine.getInstance()
        assertTrue(engine.ensureSession())
        val schema = engine.getCurrentSchema()
        val ascii = engine.isAsciiMode()
        val keys = listOf("qwertyuiop", "asdfghjkl", "zxcvbnm").flatMapIndexed { row, chars ->
            chars.mapIndexed { col, c -> c to LetterKeyRect(col * 40f + listOf(0f, 20f, 60f)[row], row * 60f, 40f, 60f) }
        }.toMap()
        val geometry = encodeLetterNeighbors(keys)
        try {
            assertTrue(engine.switchSchema("rime_ice"))
            engine.setOption("ascii_mode", false)
            fun type(x: Float, speculate: Boolean = false, enabled: Boolean = true): List<String> {
                engine.clearQueuedComposition()
                val map = if (enabled) geometry else ""
                for (c in "nihso") {
                    val touch = LetterTouch.resolve(keys, c, if (c == 's') x else .5f, .5f)
                    val measured = LetterKeyContext(map, touch)
                    if (speculate) engine.speculateKey(c.code, "rime_ice", measured, "")
                    engine.setLetterKeyContext(measured)
                    engine.processQueuedLetterKeyAndGetResult(c.code, 0, "")
                }
                assertEquals("nihso", engine.getInput())
                return engine.getAllCandidates(10).map { it.text }
            }
            val center = type(.5f)
            val left = type(.03f)
            assertEquals("你好", left.first())
            assertEquals(center.sorted(), left.sorted())
            assertEquals(center, type(.97f))
            assertEquals(left, type(.03f, speculate = true))
            assertEquals(center, type(.5f, speculate = true))
            assertFalse("你好" in type(.03f, enabled = false))
            // A neighbouring Y is evidence only for the G key. The common two-character
            // word formed by also replacing the preceding homophone must not take over.
            fun sentence(code: String, key: Char, hint: Char): String {
                engine.clearQueuedComposition()
                for (c in code) {
                    val touch = LetterTouch(c, if (c == key) hint else LetterTouch.CENTER)
                    engine.setLetterKeyContext(LetterKeyContext(geometry, touch))
                    engine.processQueuedLetterKeyAndGetResult(c.code, 0, "")
                }
                return engine.getAllCandidates(1).first().text
            }
            val literal = sentence("huoganwanle", 'g', LetterTouch.CENTER)
            assertNotEquals("火焰完了", literal)
            assertEquals(literal, sentence("huoganwanle", 'g', 'y'))
            assertEquals("先把能做的做了", sentence("xianbanengsuodezuole", 's', 'z'))
            if (InstrumentationRegistry.getArguments().getString("disposableIme") == "true") {
                val backup = java.io.File(app.cacheDir, "before-neighbour-pick.userdb.txt")
                engine.clearQueuedComposition()
                assertTrue(engine.exportUserDict(backup.absolutePath))
                try {
                    val index = type(.5f).indexOf("你好")
                    assertTrue(index >= 0)
                    val selection = engine.selectCandidateAtRevision(index, engine.currentCandidateRevision(), global = true)
                    assertEquals("你好", selection?.committedText)
                    assertEquals("你好", type(.03f).first())
                    assertEquals("你好", type(.03f, speculate = true).first())
                } finally {
                    engine.clearQueuedComposition()
                    assertTrue(engine.restoreUserDict(backup.absolutePath) >= 0)
                }
            }
        } finally {
            engine.clearQueuedComposition()
            engine.setNeighborMap("")
            if (schema.isNotEmpty()) engine.switchSchema(schema)
            engine.setOption("ascii_mode", ascii)
        }
    }
}
