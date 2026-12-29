package com.kingzcheung.xime.rime

import androidx.test.platform.app.InstrumentationRegistry
import com.kingzcheung.xime.keyboard.LetterKeyRect
import com.kingzcheung.xime.keyboard.encodeLetterNeighbors
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import java.io.File

class FullPinyinCorrectionTest {
    private val app get() = InstrumentationRegistry.getInstrumentation().targetContext
    private val engine get() = RimeEngine.getInstance()
    private val neighbors = encodeLetterNeighbors(listOf("qwertyuiop", "asdfghjkl", "zxcvbnm").flatMapIndexed { row, keys ->
        keys.mapIndexed { col, key -> key to LetterKeyRect(col * 40f + listOf(0f, 20f, 60f)[row], row * 60f, 40f, 60f) }
    }.toMap())
    private var schema = ""
    private var ascii = false
    private var swapOff = false

    @Before fun prepare() {
        assertTrue(runBlocking { RimeConfigHelper.prepareEngine(app) })
        assertTrue(engine.ensureSession())
        schema = engine.getCurrentSchema()
        ascii = engine.isAsciiMode()
        assertTrue(engine.switchSchema("rime_ice"))
        swapOff = engine.getOption("_cyime_pause_swap_off")
        engine.setOption("ascii_mode", false)
        engine.setOption("_cyime_pause_swap_off", false)
    }

    @After fun finish() {
        engine.clearQueuedComposition()
        engine.setNeighborMap("")
        engine.setOption("_cyime_pause_swap_off", swapOff)
        if (schema.isNotEmpty()) engine.switchSchema(schema)
        engine.setOption("ascii_mode", ascii)
    }

    private fun type(code: String, geometry: String = neighbors, pause: Boolean = false): List<String> {
        engine.clearQueuedComposition()
        engine.setNeighborMap(geometry)
        code.forEach { engine.processQueuedLetterKeyAndGetResult(it.code, 0, "") }
        if (pause) engine.refineOmission(engine.currentCandidateRevision())
        assertEquals(code, engine.getInput())
        return engine.getAllCandidates(10).map { it.text }
    }

    @Test fun pureInitialsHaveTheSameCredibilityWithNeighborsEnabled() {
        for ((code, word) in listOf("wsh" to "晚上好", "wsm" to "为什么", "zsh" to "早上好")) {
            fun credibility(map: String): String {
                type(code, map)
                return engine.inspectCandidates(500).first { it[0] == word }[10]
            }
            assertEquals(code, credibility(""), credibility(neighbors))
        }
    }

    @Test fun validFullSpellingsKeepTheirDictionaryReading() {
        for ((code, word) in listOf("xianzai" to "现在", "jiayou" to "加油", "youshihou" to "有时候")) {
            assertEquals(code, word, type(code).first())
            assertEquals(code, word, type(code, pause = true).first())
        }
    }

    @Test fun mixedInputDoesNotHideTheChineseSentence() {
        val mixed = engine.getOption("cyime_mixed_input")
        try {
            engine.setOption("cyime_mixed_input", true)
            assertEquals("活干完了", type("huoganwanle", pause = true).first())
            assertEquals("活干完了", type("huogabwanle", pause = true).first())
        } finally {
            engine.setOption("cyime_mixed_input", mixed)
        }
    }

    @Test fun boundarySwapObeysSwitchesAndCommitsTheWholeWordOnce() {
        val code = "yosuhihou"
        engine.setOption("_cyime_pause_swap_off", true)
        val disabled = type(code, pause = true)
        engine.setOption("_cyime_pause_swap_off", false)
        assertFalse("有时候" in disabled)
        assertFalse("有时候" in type(code, "", true))
        assertTrue("你是" in type("nsihi", pause = true))
        val before = type(code)
        val after = type(code, pause = true)
        assertEquals("有时候", after.first())
        assertTrue(before.first() in after)
        val entry = engine.inspectCandidates(1).single()
        assertEquals("0", entry[5])
        assertEquals(code.length.toString(), entry[6])
        assertEquals(1, after.count { it == "有时候" })
        val backup = File(app.cacheDir, "boundary-swap-before.userdb.txt")
        assertTrue(engine.exportUserDict(backup.absolutePath))
        try {
            val selection = engine.selectCandidateAtRevision(0, engine.currentCandidateRevision(), global = true)
            assertEquals("有时候", selection?.committedText)
            assertEquals("", engine.getInput())
        } finally {
            engine.clearQueuedComposition()
            engine.processKeyAndGetResult(0xff1b, 0)
            assertTrue(engine.restoreUserDict(backup.absolutePath) >= 0)
        }
    }
}
