package com.kingzcheung.xime.rime

import androidx.test.platform.app.InstrumentationRegistry
import com.kingzcheung.xime.model.ContextModelCatalog
import com.kingzcheung.xime.model.ContextPrediction
import com.kingzcheung.xime.model.ModelManager
import com.kingzcheung.xime.model.ModelRuntime
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

/** A Chinese context model must not reorder English/mixed candidates from other code spaces. */
class EnglishModelBoundaryTest {
    private val engine = RimeEngine.getInstance()
    private val ready = LinkedBlockingQueue<Long>()

    private fun mode(context: android.content.Context, id: String) {
        ContextPrediction.select(context, id)
        val end = System.nanoTime() + TimeUnit.SECONDS.toNanos(30)
        fun loaded() = when (id) {
            ContextPrediction.NATIVE -> ContextModelCatalog.models.none { ModelRuntime.isLoaded(it.id) }
            ContextModelCatalog.LIGHT -> ModelRuntime.isLoaded(id) && !ModelRuntime.isLoaded(ContextModelCatalog.STANDARD)
            else -> ModelRuntime.isLoaded(id)
        }
        while (!loaded() && System.nanoTime() < end) Thread.sleep(20)
        assertTrue("Model mode $id failed: ${ContextPrediction.status.value}", loaded())
    }

    private fun snapshot(code: String, prefix: String): RimeProcessResult {
        engine.clearQueuedComposition()
        ContextPrediction.invalidate()
        ready.clear()
        var result = engine.getProcessResult(true)
        for (letter in code) result = engine.processQueuedLetterKeyAndGetResult(letter.code, 0, prefix)
        val end = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(220)
        while (System.nanoTime() < end) {
            val revision = ready.poll(10, TimeUnit.MILLISECONDS) ?: continue
            engine.refineContextResult(revision)?.let { result = it }
        }
        return engine.getProcessResult(true)
    }

    private fun englishSlots(result: RimeProcessResult): Map<Int, String> =
        result.candidates.withIndex().filter { (_, candidate) -> candidate.text.any { it in 'a'..'z' || it in 'A'..'Z' } }
            .associate { (index, candidate) -> index to candidate.text }

    @Test fun modelsPreserveEnglishSlotsAcrossShortPinyinAndLiteralEnglish(): Unit = runBlocking {
        assumeTrue(InstrumentationRegistry.getArguments().getString("contextModels") == "true")
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        ContextModelCatalog.models.forEach { assertTrue(ModelManager.isModelReady(context, it.id)) }
        assertTrue(RimeConfigHelper.prepareEngine(context))
        assertTrue(engine.ensureSession())
        val oldSchema = engine.getCurrentSchema()
        val oldAscii = engine.isAsciiMode()
        val oldModel = ContextPrediction.selected(context)
        val rows = JSONArray()
        val failures = mutableListOf<String>()
        val cases = listOf("qu", "shi", "de", "du", "ni", "he", "qi", "bu", "zai", "a", "e", "o",
            "q", "d", "s", "ch", "sh", "zh", "x", "c", "t", "an", "en", "er", "ou", "ai", "wo", "you",
            "name", "shanghai", "windows", "redmi", "quic", "quick", "queue", "ok", "bug", "cpu", "json", "github")
        val baselines = mutableMapOf<Pair<String, String>, RimeProcessResult>()
        val nativeSingleDefaults = mutableSetOf<Pair<String, String>>()
        try {
            assertTrue(engine.switchSchema("rime_ice"))
            engine.setOption("ascii_mode", false)
            engine.setNeighborMap("")
            ContextPrediction.attach(context) { ready.offer(it) }
            ContextPrediction.keyboardShown()
            for (id in listOf(ContextPrediction.NATIVE, ContextModelCatalog.LIGHT, ContextModelCatalog.STANDARD)) {
                mode(context, id)
                for (prefix in listOf("", "一起")) for (code in cases) {
                    val result = snapshot(code, prefix)
                    val key = prefix to code
                    if (id == ContextPrediction.NATIVE) baselines[key] = result
                    val details = engine.inspectCandidates(32)
                    if (id == ContextPrediction.NATIVE && prefix.isEmpty()) {
                        val first = details.firstOrNull()
                        val spelling = first?.getOrNull(8).orEmpty()
                        val text = first?.getOrNull(0).orEmpty()
                        if (spelling.isNotEmpty() && ',' !in spelling && first?.getOrNull(5) == "0" &&
                            first.getOrNull(6) == code.length.toString() && text.isNotEmpty() &&
                            text.codePoints().allMatch { Character.UnicodeScript.of(it) == Character.UnicodeScript.HAN })
                            nativeSingleDefaults += key
                    }
                    val native = requireNotNull(baselines[key])
                    val beforeEnglish = englishSlots(native)
                    val afterEnglish = englishSlots(result)
                    if (id != ContextPrediction.NATIVE && beforeEnglish != afterEnglish)
                        failures += "$id prefix=$prefix code=$code"
                    if (id != ContextPrediction.NATIVE && key in nativeSingleDefaults &&
                        native.candidates.map { it.text } != result.candidates.map { it.text })
                        failures += "$id native-single-default code=$code"
                    rows.put(JSONObject().put("mode", id).put("prefix", prefix).put("code", code)
                        .put("input", result.inputText).put("candidates", JSONArray(result.candidates.map { it.text }))
                        .put("native_english_slots", JSONObject(beforeEnglish.mapKeys { it.key.toString() }))
                        .put("english_slots", JSONObject(afterEnglish.mapKeys { it.key.toString() }))
                        .put("native_single_default", key in nativeSingleDefaults)
                        .put("details", JSONArray(details.map { JSONArray(it.toList()) })))
                }
            }
        } finally {
            val directory = File(context.getExternalFilesDir("test-results"), "english-boundary").apply { mkdirs() }
            File(directory, "ordering-matrix.json").writeText(JSONObject().put("rows", rows)
                .put("failures", JSONArray(failures)).toString(2))
            engine.clearQueuedComposition()
            ContextPrediction.select(context, oldModel)
            ContextPrediction.detach()
            engine.switchSchema(oldSchema)
            engine.setOption("ascii_mode", oldAscii)
        }
        assertTrue("Model language/native-default boundaries changed: ${failures.take(12)}", failures.isEmpty())
    }
}
