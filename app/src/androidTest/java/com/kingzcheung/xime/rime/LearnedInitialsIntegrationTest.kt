package com.kingzcheung.xime.rime

import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import java.io.File

class LearnedInitialsIntegrationTest {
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
