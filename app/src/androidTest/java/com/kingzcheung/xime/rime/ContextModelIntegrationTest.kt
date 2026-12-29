package com.kingzcheung.xime.rime

import androidx.test.platform.app.InstrumentationRegistry
import com.kingzcheung.xime.model.ContextModelCatalog
import com.kingzcheung.xime.model.ContextPrediction
import com.kingzcheung.xime.model.ModelManager
import com.kingzcheung.xime.model.ModelRuntime
import org.junit.After
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test
import java.io.File
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

/** Real JNI/ORT and Rime menus, with public pinned weights staged on a disposable test device. */
class ContextModelIntegrationTest {
    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    private val engine = RimeEngine.getInstance()
    private val ready = LinkedBlockingQueue<Long>()
    private var started = false
    private var previous = ContextPrediction.NATIVE
    private var previousSchema = ""

    @Before fun prepare() {
        assumeTrue("Pass contextModels=true after staging both catalog models on a disposable device",
            InstrumentationRegistry.getArguments().getString("contextModels") == "true")
        ContextModelCatalog.models.forEach { assertTrue(it.name, ModelManager.isModelReady(context, it.id)) }
        previous = ContextPrediction.selected(context)
        // Keep the application's existing Rime directories: its preparation service can retry
        // independently, so redirecting the process singleton to another directory races startup.
        kotlinx.coroutines.runBlocking { assertTrue(RimeConfigHelper.prepareEngine(context)) }
        previousSchema = engine.getCurrentSchema()
        val directory = File(context.filesDir, "rime")
        File(directory, "context_test.schema.yaml").writeText("""
            schema:
              schema_id: context_test
              name: Context test
              version: '1'
            engine:
              processors: [ascii_composer, speller, selector, express_editor]
              segmentors: [abc_segmentor, fallback_segmentor]
              translators: [script_translator]
              filters: [cyime_candidate_policy, uniquifier]
            speller:
              alphabet: abcdefghijklmnopqrstuvwxyz
              delimiter: " '"
              algebra:
                - derive/^([a-z]).+${'$'}/${'$'}1/
            translator:
              dictionary: context_test
              enable_user_dict: false
              enable_sentence: false
              enable_completion: true
        """.trimIndent())
        File(directory, "context_test.dict.yaml").writeText("""
            ---
            name: context_test
            version: '1'
            sort: by_weight
            ...
        """.trimIndent() + "\n植物园\tzhi wu yuan\t100000\n这玩意\tzhe wan yi\t100\n植物油\tzhi wu you\t1000\n" +
            "试\tshi\t100000\n时\tshi\t20000\n是\tshi\t100\n事\tshi\t1000\n师\tshi\t2000\n")
        started = true
        assertTrue("Deploy the isolated test schema", engine.deploySchema("context_test"))
        assertTrue("Rime test schema deployment", engine.ensureSession())
        assertTrue(engine.switchSchema("context_test"))
        ContextPrediction.attach(context) { ready.offer(it) }
        ContextPrediction.keyboardShown()
    }

    @After fun finish() {
        if (!started) return
        ContextPrediction.select(context, previous)
        ContextPrediction.detach()
        engine.clearQueuedComposition()
        if (previousSchema.isNotEmpty()) engine.switchSchema(previousSchema)
    }

    private fun use(id: String) {
        ContextPrediction.select(context, id)
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(30)
        val resource = if (id == ContextPrediction.SMART) ContextModelCatalog.STANDARD else id
        while ((!ModelRuntime.isLoaded(resource) || id == ContextModelCatalog.LIGHT &&
                ModelRuntime.isLoaded(ContextModelCatalog.STANDARD)) && System.nanoTime() < deadline) Thread.sleep(20)
        assertTrue("Model load failed: ${ContextPrediction.status.value}", ModelRuntime.isLoaded(resource))
    }

    private fun type(code: String, prefix: String?): RimeProcessResult {
        engine.clearComposition()
        ContextPrediction.invalidate()
        ready.clear()
        var result = engine.getProcessResult(true)
        for (c in code) result = engine.processQueuedLetterKeyAndGetResult(c.code, 0, prefix)
        return result
    }

    private fun ranked(result: RimeProcessResult): RimeProcessResult {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10)
        while (System.nanoTime() < deadline) {
            val revision = ready.poll(100, TimeUnit.MILLISECONDS) ?: continue
            engine.refineContextResult(revision)?.let { return it }
        }
        return engine.getProcessResult(true).also {
            assertEquals("No async menu change", result.inputText, it.inputText)
        }
    }

    @Test fun smartRoutesInitialsAndKeepsFullWordsAndEmptyContextNative() {
        use(ContextPrediction.SMART)
        val full = type("zhiwuyuan", "这里是")
        assertEquals(0, engine.contextRankingState(full.engineRevision))
        assertEquals("植物园", full.candidates.first().text)
        val empty = type("zwy", "")
        assertEquals(0, engine.contextRankingState(empty.engineRevision))
        assertEquals("这玩意", ranked(type("zwy", "话说")).candidates.first().text)
        assertEquals("是", ranked(type("shi", "但是预测")).candidates.first().text)
    }

    @Test fun bothModelsRankRealMenuCandidatesAndKeepTheirOriginalCommitPaths() {
        for (id in listOf(ContextModelCatalog.LIGHT, ContextModelCatalog.STANDARD)) {
            use(id)
            val baseline = type("zwy", null)
            assertEquals("植物园", baseline.candidates.first().text)
            val result = ranked(type("zwy", "话说"))
            assertEquals("这玩意", result.candidates.first().text)
            assertEquals("植物园", result.candidates[1].text)
            assertEquals(baseline.candidates.map { it.text }.toSet(), result.candidates.map { it.text }.toSet())
            assertTrue(engine.selectCandidate(0))
            assertEquals("这玩意", engine.getProcessResult(true).committedText)
        }
    }

    @Test fun aLatePredictionKeepsTheShownLeaderAndCanBeChosenSecond() {
        for (id in listOf(ContextModelCatalog.LIGHT, ContextModelCatalog.STANDARD)) {
            use(id)
            val raw = type("zwy", "话说")
            assertEquals("植物园", raw.candidates.first().text)
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10)
            while (engine.contextRankingState(raw.engineRevision) == 1 && System.nanoTime() < deadline)
                Thread.sleep(10)
            assertEquals(2, engine.contextRankingState(raw.engineRevision))
            engine.refineContextResult(raw.engineRevision, raw.candidates.first().text)
            assertEquals(listOf("植物园", "这玩意"), engine.getCandidates().take(2))
            assertTrue(engine.selectCandidate(1))
            assertEquals("这玩意", engine.getProcessResult(true).committedText)
        }
    }

    @Test fun selectedSegmentsRankTheSuffixWithoutCommittingOrReusingOldScores() {
        assertTrue(engine.switchSchema("rime_ice"))
        engine.setOption("ascii_mode", false)
        for (id in listOf(ContextModelCatalog.LIGHT, ContextModelCatalog.STANDARD)) {
            use(id)
            for (prefix in listOf("", "我说，", null)) {
                var current = type("luanqibazao", prefix)
                for (word in listOf("乱", "七", "八")) {
                    val index = engine.getAllCandidates(128).indexOfFirst { it.text == word }
                    assertTrue(word, index >= 0)
                    val before = current.engineRevision
                    current = requireNotNull(engine.selectCandidateAtRevision(index, before, global = true))
                    assertEquals("", current.committedText)
                    assertNull(engine.refineContextResult(before))
                }
                if (prefix == null) {
                    assertEquals(0, engine.contextRankingState(current.engineRevision))
                } else {
                    assertEquals("糟", ranked(current).candidates.first().text)
                }
            }
        }
    }

    @Test fun publicationWaitsForScoresAndTimeoutRejectsLateResultsUntilNewInput() = kotlinx.coroutines.runBlocking {
        use(ContextModelCatalog.STANDARD)
        suspend fun publish(raw: RimeProcessResult, timeout: Long) = com.kingzcheung.xime.model.awaitContextRefinement(
            timeout, { ContextPrediction.completionVersion }, { ContextPrediction.awaitCompletionAfter(it) },
            { engine.contextRankingState(raw.engineRevision) }, { engine.finishOmissionPublication(raw, it) })
        val scored = publish(type("zwy", "话说"), 250L)
        assertEquals("这玩意", scored?.candidates?.first()?.text)
        val raw = type("zwy", "话说")
        val fallback = publish(raw, 0L)
        assertEquals("植物园", fallback?.candidates?.first()?.text)
        Thread.sleep(100)
        assertNull(engine.refineContextResult(raw.engineRevision))
        assertEquals("植物园", engine.getCandidates().first())
        assertEquals("这玩意", ranked(type("zwy", "话说")).candidates.first().text)
    }

    @Test fun oldInferenceCannotReplaceNewInputOrAHandHighlightedCandidate() {
        use(ContextModelCatalog.STANDARD)
        val old = type("zwy", "话说")
        val current = type("shi", "但是预测")
        assertNull(engine.refineContextResult(old.engineRevision))
        assertEquals("shi", engine.getProcessResult(true).inputText)
        assertTrue(engine.highlightCandidate(1))
        Thread.sleep(100)
        assertNull(engine.refineContextResult(current.engineRevision))
        assertTrue(engine.selectCandidate(1))
        assertEquals("时", engine.getProcessResult(true).committedText)
        val secret = type("zwy", null)
        Thread.sleep(100)
        assertEquals(secret.candidates.toList(), engine.getProcessResult(true).candidates.toList())
    }

    @Test fun enablingAModelRefinesAlreadyTypedInputWithoutAnotherKey() {
        ContextPrediction.select(context, ContextPrediction.NATIVE)
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(30)
        while (ContextModelCatalog.models.any { ModelRuntime.isLoaded(it.id) } && System.nanoTime() < deadline)
            Thread.sleep(20)
        val original = type("zwy", "话说")
        assertEquals("植物园", original.candidates.first().text)
        use(ContextModelCatalog.LIGHT)
        // The load callback first captures an unscored menu, then the scoring callback publishes it.
        val result = ranked(original)
        assertEquals("这玩意", result.candidates.first().text)
    }

    @Test fun explicitPinsKeepTheirPositionAndUnpinningRestoresContextRanking() {
        use(ContextModelCatalog.STANDARD)
        val original = type("shi", "但是预测")
        assertTrue(engine.setCandidatePinnedAtRevision("试", true, original.engineRevision))
        try {
            val pinned = ranked(engine.getProcessResult(true))
            assertEquals("试", pinned.candidates.first().text)
        } finally {
            assertTrue(engine.setCandidatePinnedAtRevision("试", false, engine.currentCandidateRevision()))
        }
        val result = ranked(engine.getProcessResult(true))
        assertEquals("是", result.candidates.first().text)
        assertEquals(5, engine.getAllCandidates(100).map { it.text }.toSet().size)
    }
}
