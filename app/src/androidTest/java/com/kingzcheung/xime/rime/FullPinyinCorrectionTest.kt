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
            fun weight(map: String): String {
                type(code, map)
                return engine.inspectCandidates(500).first { it[0] == word }[7]
            }
            assertEquals(code, weight(""), weight(neighbors))
        }
    }

    @Test fun oneStrongSentenceCorrectionPreservesTheOriginalReading() {
        val code = "nidianzaizaina"
        val literal = type(code, "").first()
        val fixed = type(code)
        assertEquals("你现在在哪", fixed.first())
        assertEquals(literal, fixed[1])
        assertEquals("你觉得怎么样", type("nijuedesenmeyang").first())
        assertEquals("你吃饭了吗", type("nichifanoema", pause = true).first())
        assertEquals("不用了谢谢", type("buyonglexiezie", pause = true).first())
        assertEquals("你现在在哪", type("nixianzaizaina", pause = true).first())
    }

    @Test fun fullSpellingAndSingleSlipKeepTheTopicWithMixedInput() {
        val mixed = engine.getOption("cyime_mixed_input")
        try {
            for (enabled in listOf(false, true)) {
                engine.setOption("cyime_mixed_input", enabled)
                for ((code, word) in listOf("huoganwanle" to "活干完了", "huogabwanle" to "活干完了",
                    "shibanwanle" to "事办完了", "zaoxiwanle" to "澡洗完了", "huoyanwanle" to "火焰完了",
                    "youganwanle" to "有感完了", "lianxiwanle" to "联系完了")) {
                    assertEquals(code, word, type(code).first())
                    assertEquals(code, word, type(code, pause = true).first())
                }
                assertFalse("活干完了" in type("huogabwanle", ""))
            }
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
        assertEquals("你是", type("nsihi", pause = true).first())
        val before = type(code)
        val after = type(code, pause = true)
        assertEquals("有时候", after.first())
        assertEquals(before.first(), after[1])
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
