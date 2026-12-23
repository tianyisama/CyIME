package com.kingzcheung.xime.ui

import android.content.Context
import android.os.ParcelFileDescriptor
import android.provider.Settings
import android.view.inputmethod.InputMethodManager
import android.widget.EditText
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.test.platform.app.InstrumentationRegistry
import com.kingzcheung.xime.model.*
import com.kingzcheung.xime.rime.*
import com.kingzcheung.xime.settings.SettingsPreferences
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import java.io.File

/** Run on an isolated device with the catalog models staged, including its real pause-correction scheduler. */
class ContextModelImeRegressionTest {
    private val renderedHeads = mutableListOf<List<String>>()
    @get:Rule val rule = createAndroidComposeRule<ComponentActivity>()
    private val engine = RimeEngine.getInstance()

    private fun scenario(prefix: String, code: String, name: String, remember: String? = null,
                         partial: String? = null): List<RimeComposition> = runBlocking {
        renderedHeads.clear()
        assumeTrue(InstrumentationRegistry.getArguments().getString("contextModels") == "true")
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        assertTrue(ModelManager.isModelReady(context, ContextModelCatalog.STANDARD))
        val previousIme = Settings.Secure.getString(context.contentResolver, Settings.Secure.DEFAULT_INPUT_METHOD)
        val ime = "${context.packageName}/com.kingzcheung.xime.service.XimeInputMethodService"
        val wasEnabled = shell("ime list -s").lineSequence().any { it == ime }
        val previousModel = ContextPrediction.selected(context)
        val previousSchema = SettingsPreferences.getCurrentSchema(context)
        var previousAscii = false
        lateinit var editor: EditText
        val frames = mutableListOf<RimeComposition>()
        val report = JSONArray()
        try {
            assertTrue(RimeConfigHelper.prepareEngine(context))
            assertTrue(engine.ensureSession())
            previousAscii = engine.isAsciiMode()
            SettingsPreferences.setCurrentSchema(context, "rime_ice")
            assertTrue(engine.switchSchema("rime_ice"))
            engine.setOption("ascii_mode", false)
            if (remember != null) repeat(3) {
                engine.clearQueuedComposition()
                for (letter in code) engine.processQueuedLetterKeyAndGetResult(letter.code, 0, null)
                val index = engine.getAllCandidates(128).indexOfFirst { it.text == remember }
                assertTrue("Learning fixture is absent", index >= 0)
                assertTrue(engine.selectCandidateByGlobalIndex(index))
                engine.getProcessResult(true)
            }
            ContextPrediction.select(context, ContextModelCatalog.STANDARD)
            shell("ime enable $ime")
            shell("ime set $ime")
            rule.setContent {
                AndroidView(factory = { context -> object : EditText(context) {
                    override fun onCreateInputConnection(outAttrs: android.view.inputmethod.EditorInfo):
                        android.view.inputmethod.InputConnection? {
                        val connection = super.onCreateInputConnection(outAttrs) ?: return null
                        if (partial == null) return connection
                        return object : android.view.inputmethod.InputConnectionWrapper(connection, false) {
                            override fun getTextBeforeCursor(n: Int, flags: Int): CharSequence? = null
                        }
                    }
                }.also { field ->
                    editor = field
                    field.setText(prefix)
                    field.setSelection(field.text.length)
                } }, modifier = Modifier.fillMaxWidth().height(100.dp))
            }
            rule.runOnUiThread {
                editor.requestFocus()
                (context.getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager)
                    .showSoftInput(editor, InputMethodManager.SHOW_IMPLICIT)
            }
            rule.waitUntil(30_000) { rule.onAllNodesWithTag("qwerty-key:a").fetchSemanticsNodes().isNotEmpty() }
            rule.waitUntil(30_000) { ModelRuntime.isLoaded(ContextModelCatalog.STANDARD) }
            for (letter in code) {
                val tag = rule.onAllNodesWithTag("qwerty-key:$letter")
                val key = if (tag.fetchSemanticsNodes().isNotEmpty()) tag.onFirst() else rule.onNodeWithText(letter.toString())
                key.performTouchInput { click() }
            }
            rule.waitUntil(10_000) { engine.getInput() == code }
            if (partial != null) {
                rule.onNodeWithContentDescription("展开候选词").performClick()
                rule.waitUntil(10_000) { rule.onAllNodesWithTag("candidate-left-rail").fetchSemanticsNodes().isNotEmpty() }
                val index = engine.getAllCandidates(128).indexOfFirst { it.text == partial }
                assertTrue("Missing partial candidate $partial", index >= 0)
                // The expanded grid skips the candidates still visible in the top row.
                val target = hasTestTag("expanded-candidate:$index") or hasTestTag("bar-candidate:$index")
                rule.waitUntil(10_000) { rule.onAllNodes(target).fetchSemanticsNodes().isNotEmpty() }
                rule.onAllNodes(target).onFirst().performTouchInput { click() }
                rule.waitUntil(10_000) { engine.readQueuedComposition()?.preedit?.startsWith(partial) == true }
            }
            val start = android.os.SystemClock.uptimeMillis()
            while (android.os.SystemClock.uptimeMillis() - start < 2_500) {
                val textKey = androidx.compose.ui.semantics.SemanticsProperties.Text
                val shown = (0..1).map { index ->
                    val config = rule.onAllNodesWithTag("bar-candidate:$index").fetchSemanticsNodes().firstOrNull()?.config
                    if (config != null && config.contains(textKey)) config[textKey].joinToString { it.text } else ""
                }
                if (shown.first().isNotEmpty()) renderedHeads += shown
                val frame = engine.readQueuedComposition()
                if (frame != null && frame.input == code) {
                    frames += frame
                    report.put(JSONObject().put("ms", android.os.SystemClock.uptimeMillis() - start)
                        .put("revision", frame.engineRevision).put("preedit", frame.preedit)
                        .put("candidates", JSONArray(frame.candidates.map { it.text })))
                }
                Thread.sleep(25)
            }
            val all = engine.getAllCandidates(128).map { it.text }
            val directory = File(context.getExternalFilesDir("test-results"), "context-regression").apply { mkdirs() }
            File(directory, "$name.json").writeText(JSONObject().put("prefix", prefix).put("code", code)
                .put("standard_loaded", ModelRuntime.isLoaded(ContextModelCatalog.STANDARD))
                .put("frames", report).put("all_candidates", JSONArray(all))
                .put("details", JSONArray(engine.inspectCandidates(64).map { JSONArray(it.toList()) })).toString(2))
            assertTrue("No composing frames", frames.isNotEmpty())
            frames
        } finally {
            engine.clearQueuedComposition()
            ContextPrediction.select(context, previousModel)
            SettingsPreferences.setCurrentSchema(context, previousSchema)
            if (previousSchema.isNotEmpty()) engine.switchSchema(previousSchema)
            engine.setOption("ascii_mode", previousAscii)
            if (!previousIme.isNullOrBlank()) shell("ime set $previousIme")
            if (!wasEnabled) shell("ime disable $ime")
        }
    }

    @Test fun expandedPartialSelectionSuppliesContextWhenEditorCannotReadBack() {
        val frames = scenario("", "huashuozwy", "expanded-partial", partial = "话说")
        assertEquals("这玩意", frames.last().candidates.first().text)
        assertEquals(1, frames.takeLast(15).map { it.candidates.first().text }.distinct().size)
    }

    @Test fun twoSelectedSyllablesDetermineTheRemainingHomophone() {
        val frames = scenario("", "chengxuyuan", "expanded-programmer", partial = "程序")
        assertEquals("员", frames.last().candidates.first().text)
    }

    @Test fun idiomContextPromotesTheCorrectHomophone() {
        val frames = scenario("乱七八", "zao", "idiom-homophone", remember = "造")
        assertEquals("糟", frames.last().candidates.first().text)
        assertEquals(1, frames.takeLast(20).map { it.candidates.map { c -> c.text } to it.preedit }.distinct().size)
    }

    @Test fun partialPinyinStopsRefreshingAfterPauseCorrectionsAndNeuralRanking() {
        val frames = scenario("", "luanqibaza", "partial-pinyin")
        val tail = frames.takeLast(30)
        assertEquals("Stopped input must settle", 1,
            tail.map { it.candidates.map { c -> c.text } to it.preedit }.distinct().size)
        assertEquals("No background revision loop", 1, tail.map { it.engineRevision }.distinct().size)
        val ranked = renderedHeads.indexOfFirst { row -> row.any { it.contains("乱七八杂") } }
        assertTrue("Prediction must be visible in the first two positions: ${renderedHeads.distinct()}", ranked >= 0)
        assertTrue("A settled prediction should remain selectable: ${renderedHeads.last()}",
            renderedHeads.last().any { it.contains("乱七八杂") })
        val settled = renderedHeads.indexOfFirst { row ->
            row.first().contains("乱七八杂") || row.first().contains("乱七八糟")
        }
        assertTrue("Missing final correction or prediction", settled >= 0)
        assertFalse("The intermediate correction menu must not flash over the ranked frame",
            renderedHeads.drop(settled + 1).any { it.first().contains("乱七八咋") })
    }

    private fun shell(command: String): String = ParcelFileDescriptor.AutoCloseInputStream(
        InstrumentationRegistry.getInstrumentation().uiAutomation.executeShellCommand(command)
    ).bufferedReader().use { it.readText() }
}
