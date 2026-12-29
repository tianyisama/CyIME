package com.kingzcheung.xime.rime

import androidx.test.platform.app.InstrumentationRegistry
import com.kingzcheung.xime.keyboard.LetterKeyRect
import com.kingzcheung.xime.keyboard.encodeLetterNeighbors
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import java.io.File

class LearnedInitialsIntegrationTest {
    @Test fun neighborCorrectionDoesNotChargeTypedInitialsAsTypos() = runBlocking {
        val app = InstrumentationRegistry.getInstrumentation().targetContext
        assertTrue(RimeConfigHelper.prepareEngine(app))
        val engine = RimeEngine.getInstance()
        assertTrue(engine.ensureSession())
        val previous = engine.getCurrentSchema()
        val ascii = engine.isAsciiMode()
        val backup = File(app.cacheDir, "initials-before.userdb.txt")
        val neighbors = encodeLetterNeighbors(listOf("qwertyuiop", "asdfghjkl", "zxcvbnm").flatMapIndexed { row, keys ->
            keys.mapIndexed { col, key -> key to LetterKeyRect(col * 40f + row * 10f, row * 60f, 40f, 60f) }
        }.toMap())
        assertTrue(engine.switchSchema("rime_ice"))
        var saved = false
        try {
            saved = engine.exportUserDict(backup.absolutePath)
            assertTrue(saved)
            engine.setOption("ascii_mode", false)
            fun type(code: String, geometry: String): Array<Array<String>> {
                engine.clearQueuedComposition()
                engine.setNeighborMap(geometry)
                code.forEach { engine.processQueuedLetterKeyAndGetResult(it.code, 0, "") }
                return engine.inspectCandidates(500)
            }
            for ((word, full, short) in listOf(Triple("晚上好", "wanshanghao", "wsh"),
                    Triple("早上好", "zaoshanghao", "zsh"), Triple("小时候", "xiaoshihou", "xsh"))) {
                val index = type(full, neighbors).indexOfFirst { it[0] == word }
                assertTrue(index >= 0 && engine.selectCandidateByGlobalIndex(index))
                assertEquals(word, engine.getProcessResult(true).committedText)
                for (code in listOf(short, short.dropLast(1) + "hh")) {
                    val plain = type(code, "").first { it[0] == word }
                    val corrected = type(code, neighbors).first { it[0] == word }
                    assertEquals(code, "user_phrase", corrected[2])
                    assertEquals(code, plain[8], corrected[8]) // same syllables
                    // Column 7 includes frequency normalization across all matches in the new engine.
                    assertTrue(plain[10].isNotEmpty())
                    assertEquals(code, plain[10], corrected[10]) // spelling credibility only
                }
            }
            assertTrue(type("nihso", neighbors).any { it[0] == "你好" })
            assertFalse(type("nihso", "").any { it[0] == "你好" })
        } finally {
            engine.clearQueuedComposition()
            engine.processKeyAndGetResult(0xff1b, 0)
            engine.setNeighborMap("")
            if (saved) assertTrue(engine.restoreUserDict(backup.absolutePath) >= 0)
            if (previous.isNotEmpty()) engine.switchSchema(previous)
            engine.setOption("ascii_mode", ascii)
        }
    }

    @Test fun repeatedExplicitPicksBelongOnlyToTheTypedInitials() = runBlocking {
        org.junit.Assume.assumeTrue(InstrumentationRegistry.getArguments().getString("disposableIme") == "true")
        val app = InstrumentationRegistry.getInstrumentation().targetContext
        val engine = RimeEngine.getInstance()
        assertTrue(RimeConfigHelper.prepareEngine(app))
        assertTrue(engine.ensureSession())
        val schema = engine.getCurrentSchema()
        val ascii = engine.isAsciiMode()
        assertTrue(engine.switchSchema("rime_ice"))
        engine.setOption("ascii_mode", false)
        val backup = File(app.cacheDir, "before-initial-picks.txt")
        val saved = File(app.cacheDir, "after-initial-picks.txt")
        assertTrue(engine.exportUserDict(backup.absolutePath))
        fun votes(snapshot: File, code: String, word: String): Set<Long> =
            snapshot.useLines { rows ->
                rows.flatMap { row ->
                    val fields = row.split('\t', limit = 3)
                    if (fields.size != 3 || fields[1] != word) return@flatMap emptySequence<Long>()
                    fields[2].splitToSequence(' ').filter { it.startsWith("i=") }
                        .flatMap { it.removePrefix("i=").splitToSequence(',') }
                        .filter { it.substringBefore(':') == code }
                        .map { it.substringAfter(':').toLong() }
                }.toSet()
            }
        fun menu(keys: String): List<String> {
            engine.clearQueuedComposition()
            for (c in keys) engine.processQueuedLetterKeyAndGetResult(c.code, 0, "")
            return engine.getAllCandidates(256).map { it.text }
        }
        fun pick(keys: String, text: String, explicit: Boolean = true) {
            val index = menu(keys).indexOf(text)
            assertTrue("$keys missing $text", index >= 0)
            val result = engine.selectCandidateAtRevision(index, engine.currentCandidateRevision(),
                global = true, explicitChoice = explicit)
            assertEquals(text, result?.committedText)
        }
        try {
            val original = menu("zsh").first()
            val preferred = if (original == "早上好") "真是" else "早上好"
            // Ordinary Rime frequency learning can promote a word on its own.
            // Only intentional picks may add spelling-specific selection ticks.
            val prior = votes(backup, "zsh", preferred)
            repeat(3) { pick("zsh", preferred, explicit = false) }
            engine.clearQueuedComposition()
            assertTrue(engine.exportUserDict(saved.absolutePath))
            assertEquals(prior, votes(saved, "zsh", preferred))
            repeat(3) { pick("zsh", preferred) }
            assertEquals(preferred, menu("zsh").first())
            engine.clearQueuedComposition()
            assertTrue(engine.exportUserDict(saved.absolutePath))
            assertEquals(3, (votes(saved, "zsh", preferred) - prior).size)
            repeat(6) { pick("zhishi", "只是") }
            repeat(3) { pick("zheshiwode", "这是我的") }
            assertEquals(preferred, menu("zsh").first())
            engine.setIncognito(true)
            repeat(4) { pick("zsh", original) }
            engine.setIncognito(false)
            assertEquals(preferred, menu("zsh").first())
            pick("zsh", original)
            assertEquals(preferred, menu("zsh").first())
            repeat(2) { pick("zsh", original) }
            assertEquals(original, menu("zsh").first())
            engine.clearQueuedComposition()
            assertTrue(engine.restoreUserDict(saved.absolutePath) >= 0)
            assertEquals(preferred, menu("zsh").first())
            repeat(3) { pick("wsh", "晚上好") }
            assertEquals("晚上好", menu("wsh").first())
        } finally {
            engine.clearQueuedComposition()
            engine.setIncognito(false)
            assertTrue(engine.restoreUserDict(backup.absolutePath) >= 0)
            if (schema.isNotEmpty()) engine.switchSchema(schema)
            engine.setOption("ascii_mode", ascii)
        }
    }

    @Test fun learnedWordsAreFoundAcrossAmbiguousInitialsAndStayAheadOfAutomaticMixedInput() = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        assertTrue(RimeConfigHelper.prepareEngine(context))
        val engine = RimeEngine.getInstance()
        val original = engine.getCurrentSchema()
        val root = File(context.filesDir, "rime")
        val id = "learned_initials_regression"
        File(root, "$id.schema.yaml").writeText("""
            schema:
              schema_id: $id
              name: Learned initials regression
              version: '1'
            engine:
              processors: [ascii_composer, speller, selector, express_editor]
              segmentors: [abc_segmentor, fallback_segmentor]
              translators: [script_translator, cyime_mixed_input]
              filters: [cyime_mixed_order, uniquifier]
            speller:
              alphabet: abcdefghijklmnopqrstuvwxyzABCDEFGHIJKLMNOPQRSTUVWXYZ
              delimiter: " '"
              algebra:
                - abbrev/^([a-z]).+${'$'}/${'$'}1/
                - abbrev/^([zcs]h).+${'$'}/${'$'}1/
            translator:
              dictionary: $id
              enable_sentence: false
              enable_completion: false
        """.trimIndent())
        File(root, "$id.dict.yaml").writeText("---\nname: $id\nversion: '1'\nsort: by_weight\n...\n" +
            "只是\tzhi shi\t1000000\n早上\tzao shang\t1000000\n早上好\tzao shang hao\t100\n" +
            "小时\txiao shi\t1000000\n小时候\txiao shi hou\t100\n好\thao\t100\n")
        try {
            assertTrue(engine.deploySchema(id))
            assertTrue(engine.ensureSession())
            assertTrue(engine.switchSchema(id))
            engine.setIncognito(false)
            fun type(code: String, mixed: Boolean = false): List<RimeCandidate> {
                engine.clearComposition()
                engine.setOption("ascii_mode", false)
                engine.setOption("cyime_mixed_input", mixed)
                code.forEach { engine.processQueuedLetterKeyAndGetResult(it.code, 0, "") }
                return engine.getAllCandidates(200).toList()
            }
            for ((word, code, initials) in listOf(Triple("早上好", "zaoshanghao", "zsh"), Triple("小时候", "xiaoshihou", "xsh"))) {
                repeat(4) {
                    val index = type(code).indexOfFirst { it.text == word }
                    assertTrue(index >= 0)
                    assertTrue(engine.selectCandidateByGlobalIndex(index))
                    assertEquals(word, engine.getProcessResult(true).committedText)
                }
                assertEquals(initials, word, type(initials).first().text)
            }
            assertEquals("早上好", type("zshh", true).first().text)
            assertEquals("Zsh好", type("Zshh", true).first().text)
        } finally {
            engine.clearComposition()
            if (original.isNotEmpty()) engine.switchSchema(original)
        }
    }
}
