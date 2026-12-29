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

    @Test fun rollbackOnlyTouchesTheMostRecentMatchingTransactionOnce() = isolated {
        val file = File(InstrumentationRegistry.getInstrumentation().targetContext.cacheDir, "retry-undo.userdb.txt")
        fun entries(word: String): List<String> {
            // ESC finishes the preceding pending Rime transaction. Otherwise the
            // baseline export lags one pick behind the snapshot after undo.
            engine.clearQueuedComposition()
            engine.processKeyAndGetResult(0xff1b, 0)
            assertTrue(engine.exportUserDict(file.absolutePath))
            return file.readLines().filter { it.split('\t').getOrNull(1) == word }.sorted()
        }
        for ((keys, word) in listOf("miao" to "喵", "zsh" to "早上好")) {
            repeat(3) { pick(keys, word) }
            val original = entries(word)
            assertTrue("No learned row for $word", original.isNotEmpty())
            pick(keys, word)
            assertEquals(1, engine.unlearn("$word\t1", latestOnly = true))
            assertEquals("Undo must restore prior votes for $keys", original, entries(word))
            assertEquals(0, engine.unlearn("$word\t1", latestOnly = true))
            assertEquals("A duplicate rejection cannot charge an older selection", original, entries(word))
            pick("nihao", "你好")
            assertEquals(0, engine.unlearn("$word\t1", latestOnly = true))
            assertEquals(original, entries(word))
        }
    }

    @Test fun sameKeyRetryDoesNotRepeatTheLastTwoDeletedChoices() = isolated {
        val history = engine.rejectedCommit
        val keys = "miao"
        fun retype(deleted: String): List<String> {
            engine.clearQueuedComposition()
            val context = CursorText.join("", "", deleted)
            for (key in keys) engine.processQueuedLetterKeyAndGetResult(key.code, 0, context)
            engine.refineOmission(engine.currentCandidateRevision())
            return engine.getAllCandidates(64).map { it.text }
        }
        try {
            val initial = menu(keys)
            val first = initial.first()
            assertEquals(first, choose(first).committedText)
            assertEquals(first, history.beforeBackspace(first, false))
            assertEquals(1, engine.unlearn("$first\t1", latestOnly = true))
            val next = retype(first)
            assertTrue("The old word must still be selectable: $next", next.indexOf(first) in 1..2)
            val second = next.first()
            assertEquals(second, choose(second).committedText)
            assertEquals(second, history.beforeBackspace(second, false))
            assertEquals(1, engine.unlearn("$second\t1", latestOnly = true))
            val last = retype(second)
            assertTrue("New first choice needed: $last", last.first() !in setOf(first, second))
            assertTrue(last.containsAll(listOf(first, second)))
            assertEquals(first, choose(first).committedText)
            assertEquals(first, menu(keys).first())
        } finally {
            history.clear()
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
