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
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test

/** Production InputConnection → key queue → async model → displayed candidate → normal commit. */
class ContextModelImeTest {
    @get:Rule val rule = createAndroidComposeRule<ComponentActivity>()

    @Test fun softwareKeyboardUsesTheEditorPrefixAndPublishesTheScoredCandidate(): Unit = runBlocking {
        assumeTrue(InstrumentationRegistry.getArguments().getString("contextModels") == "true")
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        assertTrue(ModelManager.isModelReady(context, ContextModelCatalog.STANDARD))
        val previousIme = Settings.Secure.getString(context.contentResolver, Settings.Secure.DEFAULT_INPUT_METHOD)
        val ime = "${context.packageName}/com.kingzcheung.xime.service.XimeInputMethodService"
        val wasEnabled = shell("ime list -s").lineSequence().any { it == ime }
        val oldModel = ContextPrediction.selected(context)
        val oldSchema = SettingsPreferences.getCurrentSchema(context)
        val engine = RimeEngine.getInstance()
        var originalAscii = false
        lateinit var editor: EditText
        try {
            assertTrue(RimeConfigHelper.prepareEngine(context))
            assertTrue(engine.ensureSession())
            originalAscii = engine.isAsciiMode()
            SettingsPreferences.setCurrentSchema(context, "rime_ice")
            assertTrue(engine.switchSchema("rime_ice"))
            engine.setOption("ascii_mode", false)
            ContextPrediction.select(context, ContextModelCatalog.STANDARD)
            shell("ime enable $ime")
            shell("ime set $ime")
            rule.setContent {
                AndroidView(factory = { EditText(it).also { field ->
                    editor = field
                    field.setText("话说")
                    field.setSelection(field.text.length)
                } }, modifier = Modifier.fillMaxWidth().height(100.dp))
            }
            rule.runOnUiThread {
                editor.requestFocus()
                (context.getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager)
                    .showSoftInput(editor, InputMethodManager.SHOW_IMPLICIT)
            }
            rule.waitUntil(30_000) { rule.onAllNodesWithTag("qwerty-key:w").fetchSemanticsNodes().isNotEmpty() }
            for (letter in "zwy") {
                // The last letter row uses text labels, as in the existing real keyboard regression tests.
                val key = if (letter == 'z') rule.onNodeWithText("z") else rule.onNodeWithTag("qwerty-key:$letter")
                key.performTouchInput { click() }
            }
            rule.waitUntil(10_000) { engine.getInput() == "zwy" }
            rule.waitUntil(10_000) { engine.getCandidates().firstOrNull() == "这玩意" }
            rule.onAllNodesWithText("这玩意").onFirst().performTouchInput { click() }
            rule.waitUntil(5_000) {
                var value = ""
                rule.runOnUiThread { value = editor.text.toString() }
                value == "话说这玩意"
            }
        } finally {
            engine.clearQueuedComposition()
            ContextPrediction.select(context, oldModel)
            SettingsPreferences.setCurrentSchema(context, oldSchema)
            if (oldSchema.isNotEmpty()) engine.switchSchema(oldSchema)
            engine.setOption("ascii_mode", originalAscii)
            if (!previousIme.isNullOrEmpty()) shell("ime set $previousIme")
            if (!wasEnabled) shell("ime disable $ime")
        }
    }

    private fun shell(command: String): String = ParcelFileDescriptor.AutoCloseInputStream(
        InstrumentationRegistry.getInstrumentation().uiAutomation.executeShellCommand(command)
    ).bufferedReader().use { it.readText() }
}
