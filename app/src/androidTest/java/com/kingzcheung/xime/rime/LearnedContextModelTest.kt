package com.kingzcheung.xime.rime

import androidx.test.platform.app.InstrumentationRegistry
import com.kingzcheung.xime.model.ContextModelCatalog
import com.kingzcheung.xime.model.ContextPrediction
import com.kingzcheung.xime.model.ModelManager
import com.kingzcheung.xime.model.ModelRuntime
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

class LearnedContextModelTest {
    @Test fun repeatedChoicesRemainEffectiveWithoutBlockingContextualAlternatives() = runBlocking {
        assumeTrue(InstrumentationRegistry.getArguments().getString("contextModels") == "true")
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        ContextModelCatalog.models.forEach { assertTrue(ModelManager.isModelReady(context, it.id)) }
        assertTrue(RimeConfigHelper.prepareEngine(context))
        val engine = RimeEngine.getInstance()
        val oldSchema = engine.getCurrentSchema()
        val oldModel = ContextPrediction.selected(context)
        val ready = LinkedBlockingQueue<Long>()
        val root = File(context.filesDir, "rime")
        fun type(code: String, prefix: String = ""): RimeProcessResult {
            engine.clearQueuedComposition()
            ContextPrediction.invalidate()
            ready.clear()
            var result = engine.getProcessResult(true)
            code.forEach { result = engine.processQueuedLetterKeyAndGetResult(it.code, 0, prefix) }
            val end = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(400)
            while (System.nanoTime() < end) ready.poll(10, TimeUnit.MILLISECONDS)?.let {
                engine.refineContextResult(it)?.let { updated -> result = updated }
            }
            return engine.getProcessResult(true)
        }
        try {
            ContextPrediction.attach(context) { ready.offer(it) }
            ContextPrediction.keyboardShown()
            for (model in listOf(ContextModelCatalog.LIGHT, ContextModelCatalog.STANDARD)) {
                val id = "learned_context_${model.substringAfter('-')}"
                File(root, "$id.schema.yaml").writeText("""
                    schema:
                      schema_id: $id
                      name: Learned context regression
                      version: '1'
                    engine:
                      processors: [ascii_composer, speller, selector, express_editor]
                      segmentors: [abc_segmentor, fallback_segmentor]
                      translators: [script_translator]
                      filters: [uniquifier]
                    speller:
                      alphabet: abcdefghijklmnopqrstuvwxyz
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
                    "这时候\tzhe shi hou\t1000000\n早上好\tzao shang hao\t100\n" +
                    "植物园\tzhi wu yuan\t100000\n这玩意\tzhe wan yi\t100\n" +
                    "苗\tmiao\t100000\n妙\tmiao\t90000\n秒\tmiao\t80000\n描\tmiao\t70000\n喵\tmiao\t100\n")
                assertTrue(engine.deploySchema(id))
                assertTrue(engine.ensureSession())
                assertTrue(engine.switchSchema(id))
                engine.setOption("ascii_mode", false)
                engine.setIncognito(false)
                ContextPrediction.select(context, model)
                val end = System.nanoTime() + TimeUnit.SECONDS.toNanos(30)
                while ((!ModelRuntime.isLoaded(model) || model == ContextModelCatalog.LIGHT &&
                        ModelRuntime.isLoaded(ContextModelCatalog.STANDARD)) && System.nanoTime() < end) Thread.sleep(20)
                assertTrue(ModelRuntime.isLoaded(model))
                for ((word, code) in listOf("早上好" to "zshh", "植物园" to "zwy")) {
                    repeat(12) {
                        type(code)
                        val index = engine.getAllCandidates(100).indexOfFirst { it.text == word }
                        assertTrue(index >= 0)
                        assertTrue(engine.selectCandidateByGlobalIndex(index))
                        assertEquals(word, engine.getProcessResult(true).committedText)
                    }
                }
                assertEquals(model, "早上好", type("zshh").candidates.first().text)
                assertEquals(model, "这玩意", type("zwy", "话说").candidates.first().text)
                repeat(4) {
                    val row = type("miao").candidates.indexOfFirst { it.text == "喵" }
                    assertTrue(row >= 0 && engine.selectCandidateByGlobalIndex(row))
                    assertEquals("喵", engine.getProcessResult(true).committedText)
                }
                assertEquals(model, "喵", type("miao").candidates.first().text)
                for (code in listOf("m", "miao")) {
                    val top = type(code, "早上好").candidates.take(3).map { it.text }
                    assertTrue("$model $code: $top", "喵" in top)
                }
            }
        } finally {
            engine.clearQueuedComposition()
            ContextPrediction.select(context, oldModel)
            ContextPrediction.detach()
            if (oldSchema.isNotEmpty()) engine.switchSchema(oldSchema)
        }
    }
}
