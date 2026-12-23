package com.kingzcheung.xime.rime

import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test

/** End-to-end menu checks on the real full-pinyin schema and a disposable user dictionary. */
class FixedPhraseTest {
    private val engine get() = RimeEngine.getInstance()
    private fun menu(code: String): List<String> {
        engine.clearQueuedComposition()
        for (key in code) engine.processQueuedLetterKeyAndGetResult(key.code, 0, "")
        return engine.getAllCandidates(256).map { it.text }
    }

    private fun choose(word: String, explicit: Boolean = true): RimeProcessResult {
        val index = engine.getAllCandidates(256).indexOfFirst { it.text == word }
        assertTrue("Missing $word for ${engine.getInput()}", index >= 0)
        return checkNotNull(engine.selectCandidateAtRevision(index, engine.currentCandidateRevision(),
            global = true, explicitChoice = explicit))
    }

    private fun pick(code: String, word: String, explicit: Boolean = true) {
        menu(code)
        assertEquals(word, choose(word, explicit).committedText)
    }

    private fun isolated(block: () -> Unit) {
        assumeTrue(InstrumentationRegistry.getArguments().getString("disposableIme") == "true")
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        assertTrue(runBlocking { RimeConfigHelper.prepareEngine(context) })
        assertTrue(engine.ensureSession())
        val old = engine.getCurrentSchema()
        val ascii = engine.isAsciiMode()
        assertTrue(engine.switchSchema("rime_ice"))
        engine.setOption("ascii_mode", false)
        engine.setIncognito(false)
        val before = File(context.cacheDir, "fixed-phrase-before.userdb.txt")
        engine.clearQueuedComposition()
        assertTrue(engine.exportUserDict(before.absolutePath))
        try { block() } finally {
            engine.clearQueuedComposition()
            engine.setIncognito(false)
            assertTrue(engine.restoreUserDict(before.absolutePath) >= 0)
            if (old.isNotEmpty()) engine.switchSchema(old)
            engine.setOption("ascii_mode", ascii)
        }
    }

    @Test fun associationReplacesThePrefixVoteAndSupportsFullSpelling() = isolated {
        repeat(3) {
            pick("zsh", "早上")
            assertTrue(engine.learnAssociation("早上", "好"))
            assertFalse(engine.learnAssociation("早上", "好"))
        }
        assertEquals("早上好", menu("zsh").first())
        assertEquals("早上好", menu("zaoshanghao").first())
        repeat(8) {
            pick("zhishi", "只是")
            pick("zaoshang", "早上")
            pick("zheshi", "这是")
        }
        assertEquals("早上好", menu("zsh").first())
        pick("wan", "晚")
        assertFalse(engine.learnAssociation("早上", "好"))
        pick("zaoshang", "早上")
        engine.setIncognito(true)
        assertFalse(engine.learnAssociation("早上", "好"))
    }

    @Test fun assembledPhraseKeepsItsWholeReadingAcrossCompetition() = isolated {
        repeat(8) {
            pick("kaishibailan", "开始摆烂")
            pick("keshikanbuliao", "可是看不了")
        }
        val code = "kangshenkaibole"
        val word = "康神开播了"
        repeat(3) {
            menu(code)
            for (part in listOf("康", "神", "开播")) assertEquals("", choose(part).committedText)
            assertEquals(word, choose("了").committedText)
        }
        assertEquals(word, menu("kskbl").first())
        assertEquals(word, menu(code).first())
        repeat(10) { pick("keshikanbuliao", "可是看不了", explicit = false) }
        assertEquals(word, menu("kskbl").first())
    }

    @Test fun polyphonicAssociationUsesTheReadingOfTheWholeWord() = isolated {
        pick("yin", "银")
        assertTrue(engine.learnAssociation("银", "行"))
        val file = File(InstrumentationRegistry.getInstrumentation().targetContext.cacheDir, "joined-reading.txt")
        assertTrue(engine.exportUserDict(file.absolutePath))
        assertTrue(file.readLines().any { it.startsWith("yin hang \t银行\t") && it.contains(" i=+:") })
    }
}
