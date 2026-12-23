package com.kingzcheung.xime.ui

import android.content.Context
import android.content.ContextWrapper
import android.view.View
import android.view.ViewGroup
import android.view.inspector.WindowInspector
import androidx.test.filters.SdkSuppress
import com.kingzcheung.xime.service.XimeInputMethodService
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
import com.kingzcheung.xime.rime.RimeConfigHelper
import com.kingzcheung.xime.rime.RimeEngine
import com.kingzcheung.xime.settings.SettingsPreferences
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test

@SdkSuppress(minSdkVersion = 29)
class JoinedAssociationImeTest {
    @get:Rule val rule = createAndroidComposeRule<ComponentActivity>()

    @Test fun associationPicksTeachTheJoinedWordAfterThreeSelections(): Unit = runBlocking {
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
            rule.waitUntil(30_000) {
                visible("qwerty-key:m") && rule.runOnUiThread {
                    val service = WindowInspector.getGlobalWindowViews().firstNotNullOfOrNull(::findIme)
                    service != null && service.inputReadiness.ticket() != null && !service.uiState.value.isDeploying
                }
            }
        }
        fun type(code: String) {
            code.forEachIndexed { i, c ->
                rule.onNodeWithTag("qwerty-key:$c").performTouchInput { click() }
                rule.waitUntil(10_000) { engine.getInput() == code.take(i + 1) && visible("bar-candidate:0") }
            }
        }
        fun resetAndReopen() {
            rule.runOnUiThread { input.hideSoftInputFromWindow(editor.windowToken, 0) }
            rule.waitUntil(10_000) { !visible("qwerty-key:m") }
            rule.runOnUiThread {
                editor.setText("")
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
            repeat(3) { AssociationManager.recordSelection("早上", "好") }
            shell("ime enable $ime")
            shell("ime set $ime")
            rule.setContent {
                AndroidView(factory = { EditText(it).also { field -> editor = field } },
                    modifier = Modifier.fillMaxWidth().height(100.dp))
            }
            show()

            repeat(3) { times ->
                type("zaoshang")
                rule.onNodeWithTag("bar-candidate:0").assertTextContains("早上", substring = true).performClick()
                rule.waitUntil(10_000) { visible("bar-association:0") }
                rule.onNodeWithTag("bar-association:0").assertTextContains("好", substring = true).performClick()
                rule.waitUntil(5_000) { rule.runOnUiThread { editor.text.toString() == "早上好".repeat(times + 1) } }
            }
            resetAndReopen()
            type("zsh")
            rule.waitUntil(5_000) { engine.getCandidates().firstOrNull() == "早上好" }
            rule.onNodeWithTag("bar-candidate:0").assertTextContains("早上好", substring = true)
                .performTouchInput { click() }
            rule.waitUntil(5_000) { engine.getInput().isEmpty() && rule.runOnUiThread { editor.text.toString() == "早上好" } }
        } finally {
            engine.clearQueuedComposition()
            if (!previous.isNullOrBlank()) shell("ime set $previous")
            if (!enabled) shell("ime disable $ime")
        }
    }

    private fun findIme(view: View): XimeInputMethodService? {
        var current: Context? = view.context
        while (current != null) {
            if (current is XimeInputMethodService) return current
            current = (current as? ContextWrapper)?.baseContext?.takeUnless { it === current }
        }
        if (view is ViewGroup) for (i in 0 until view.childCount) findIme(view.getChildAt(i))?.let { return it }
        return null
    }

    private fun shell(command: String) = ParcelFileDescriptor.AutoCloseInputStream(
        InstrumentationRegistry.getInstrumentation().uiAutomation.executeShellCommand(command)
    ).bufferedReader().use { it.readText() }
}
