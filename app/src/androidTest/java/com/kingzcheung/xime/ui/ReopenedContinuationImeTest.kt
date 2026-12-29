package com.kingzcheung.xime.ui

import android.content.Context
import android.os.ParcelFileDescriptor
import android.provider.Settings
import android.view.inputmethod.InputMethodManager
import android.widget.EditText
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.test.platform.app.InstrumentationRegistry
import com.kingzcheung.xime.association.AssociationManager
import com.kingzcheung.xime.association.PersonalLearningData
import com.kingzcheung.xime.model.ContextModelCatalog
import com.kingzcheung.xime.model.ContextPrediction
import com.kingzcheung.xime.model.ModelRuntime
import com.kingzcheung.xime.rime.RimeConfigHelper
import com.kingzcheung.xime.rime.RimeEngine
import com.kingzcheung.xime.settings.SettingsPreferences
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test

class ReopenedContinuationImeTest {
    @get:Rule val rule = createAndroidComposeRule<ComponentActivity>()

    @Test fun repeatedAssociationSurvivesHideAndReopenAndCommitsThePressedReading(): Unit = runBlocking {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        assumeTrue(InstrumentationRegistry.getArguments().getString("disposableIme") == "true")
        val app = instrumentation.targetContext
        val previous = Settings.Secure.getString(app.contentResolver, Settings.Secure.DEFAULT_INPUT_METHOD)
        val ime = "${app.packageName}/com.kingzcheung.xime.service.XimeInputMethodService"
        val enabled = shell("ime list -s").lineSequence().any { it == ime }
        val engine = RimeEngine.getInstance()
        val input = app.getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager
        lateinit var editor: EditText
        fun visible(tag: String) = rule.onAllNodesWithTag(tag).fetchSemanticsNodes().isNotEmpty()
        fun show() {
            rule.runOnUiThread {
                editor.requestFocus()
                input.showSoftInput(editor, InputMethodManager.SHOW_IMPLICIT)
            }
            rule.waitUntil(15_000) { visible("qwerty-key:m") }
        }
        fun type(code: String) {
            code.forEach { c -> rule.onNodeWithTag("qwerty-key:$c").performTouchInput { click() } }
            rule.waitUntil(10_000) { engine.getInput() == code && visible("bar-candidate:0") }
        }
        fun resetAndReopen(prefix: String = "早上好") {
            rule.runOnUiThread { input.hideSoftInputFromWindow(editor.windowToken, 0) }
            rule.waitUntil(10_000) { !visible("qwerty-key:m") }
            rule.runOnUiThread {
                editor.setText(prefix)
                editor.setSelection(editor.length())
            }
            show()
        }
        try {
            assertTrue(RimeConfigHelper.prepareEngine(app))
            assertTrue(engine.ensureSession())
            SettingsPreferences.setCurrentSchema(app, "rime_ice")
            assertTrue(engine.switchSchema("rime_ice"))
            engine.setOption("ascii_mode", false)
            assertTrue(AssociationManager.initialize(app))
            AssociationManager.importLearningData(app, PersonalLearningData(), false)
            repeat(3) { AssociationManager.recordSelection("早上好", "喵") }
            ContextPrediction.select(app, ContextModelCatalog.STANDARD)
            shell("ime enable $ime")
            shell("ime set $ime")
            rule.setContent {
                AndroidView(factory = { EditText(it).also { field -> editor = field } },
                    modifier = Modifier.fillMaxWidth().height(100.dp))
            }
            show()
            rule.waitUntil(30_000) { ModelRuntime.isLoaded(ContextModelCatalog.STANDARD) }
            type("zaoshanghao")
            rule.onNodeWithTag("bar-candidate:0").assertTextContains("早上好", substring = true).performClick()
            rule.waitUntil(10_000) { visible("bar-association:0") }
            rule.onNodeWithTag("bar-association:0").assertTextContains("喵", substring = true).performClick()
            rule.waitUntil(5_000) { engine.getInput().isEmpty() }
            rule.runOnIdle { assertEquals("早上好喵", editor.text.toString()) }
            for (code in listOf("m", "miao")) {
                resetAndReopen()
                type(code)
                Thread.sleep(600) // let both pause correction and async scoring finish
                rule.onNodeWithTag("bar-candidate:0").assertTextContains("喵", substring = true)
                    .performTouchInput { click() }
                rule.waitUntil(5_000) { engine.getInput().isEmpty() }
                rule.runOnIdle { assertEquals("早上好喵", editor.text.toString()) }
            }
            // Both PRs active: a provisional prefix has the same preference as the committed prefix.
            resetAndReopen("")
            type("zaoshanghaomiao")
            rule.onNodeWithContentDescription("展开候选词").performClick()
            rule.waitUntil(10_000) { visible("candidate-left-rail") }
            val index = engine.getAllCandidates(128).indexOfFirst { it.text == "早上好" }
            assertTrue(index >= 0)
            val choice = hasTestTag("expanded-candidate:$index") or hasTestTag("bar-candidate:$index")
            rule.waitUntil(10_000) { rule.onAllNodes(choice).fetchSemanticsNodes().isNotEmpty() }
            rule.onAllNodes(choice).onFirst().performTouchInput { click() }
            rule.waitUntil(10_000) { engine.readPinyinEditSnapshot().getOrNull(3) == "早上好" }
            Thread.sleep(600)
            rule.onNodeWithTag("bar-candidate:0").assertTextContains("喵", substring = true)
                .performTouchInput { click() }
            rule.waitUntil(5_000) { engine.getInput().isEmpty() && rule.runOnUiThread { editor.text.toString() == "早上好喵" } }
            assertTrue(AssociationManager.learningData(app).selections.single {
                it.context == "早上好" && it.text == "喵"
            }.weight > 3.2f)

            // A different prefix still exposes the frequent full-syllable choice,
            // even after both the native pause and asynchronous ranking.
            resetAndReopen("晚上好")
            type("miao")
            Thread.sleep(600)
            val top = engine.getCandidates().take(3)
            val frequent = top.indexOf("喵")
            assertTrue("Frequent character missing in $top", frequent >= 0)
            rule.onNodeWithTag("bar-candidate:$frequent").assertTextContains("喵", substring = true)
                .performTouchInput { click() }
            rule.waitUntil(5_000) { engine.getInput().isEmpty() &&
                rule.runOnUiThread { editor.text.toString() == "晚上好喵" } }
        } finally {
            engine.clearQueuedComposition()
            ContextPrediction.select(app, ContextPrediction.NATIVE)
            if (!previous.isNullOrBlank()) shell("ime set $previous")
            if (!enabled) shell("ime disable $ime")
        }
    }

    private fun shell(command: String) = ParcelFileDescriptor.AutoCloseInputStream(
        InstrumentationRegistry.getInstrumentation().uiAutomation.executeShellCommand(command)
    ).bufferedReader().use { it.readText() }
}
