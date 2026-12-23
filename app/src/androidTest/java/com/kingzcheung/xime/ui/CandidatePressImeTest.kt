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
class CandidatePressImeTest {
    @get:Rule val rule = createAndroidComposeRule<ComponentActivity>()

    @Test fun pressKeepsTheRenderedWordWhenModelRankingChangesBeforeRelease(): Unit = runBlocking {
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
        val backup = java.io.File(context.cacheDir, "candidate-press-before.userdb.txt")
        var backedUp = false
        val oldLongPress = shell("settings get secure long_press_timeout").trim()
        lateinit var editor: EditText
        try {
            assertTrue(RimeConfigHelper.prepareEngine(context))
            assertTrue(engine.ensureSession())
            originalAscii = engine.isAsciiMode()
            SettingsPreferences.setCurrentSchema(context, "rime_ice")
            assertTrue(engine.switchSchema("rime_ice"))
            engine.setOption("ascii_mode", false)
            backedUp = engine.exportUserDict(backup.absolutePath)
            assertTrue(backedUp)
            ContextPrediction.select(context, ContextPrediction.NATIVE)
            rule.waitUntil(30_000) {
                !ModelRuntime.isLoaded(ContextModelCatalog.STANDARD) && !ModelRuntime.isLoaded(ContextModelCatalog.LIGHT)
            }
            engine.clearQueuedComposition()
            assertEquals(1, engine.learn("就\tjiu\t64"))
            shell("settings put secure long_press_timeout 10000")
            shell("ime enable $ime")
            shell("ime set $ime")
            rule.setContent {
                AndroidView(factory = { EditText(it).also { field ->
                    editor = field
                    field.setText("我研")
                    field.setSelection(field.text.length)
                } }, modifier = Modifier.fillMaxWidth().height(100.dp))
            }
            rule.runOnUiThread {
                editor.requestFocus()
                (context.getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager)
                    .showSoftInput(editor, InputMethodManager.SHOW_IMPLICIT)
            }
            rule.waitUntil(30_000) { rule.onAllNodesWithTag("qwerty-key:w").fetchSemanticsNodes().isNotEmpty() }
            for (letter in "jiu") rule.onNodeWithTag("qwerty-key:$letter").performTouchInput { click() }
            rule.waitUntil(10_000) { engine.getInput() == "jiu" && engine.getCandidates().isNotEmpty() }
            // Enable inference after the menu has settled. The leading word must now stay
            // fixed, so exercise the actual position that a late prediction can replace.
            rule.waitUntil(5_000) { rule.onAllNodesWithTag("bar-candidate:1").fetchSemanticsNodes().isNotEmpty() }
            Thread.sleep(120)
            val before = engine.getCandidates()
            assertEquals("Native fixture", "就", before.first())
            val pressedWord = before[1]
            assertNotEquals("The prediction must have room to move", "究", pressedWord)
            val second = rule.onNodeWithTag("bar-candidate:1")
            second.assertTextContains(pressedWord, substring = true)
            second.performTouchInput { down(center) }
            ContextPrediction.select(context, ContextModelCatalog.STANDARD)
            rule.waitUntil(30_000) {
                ModelRuntime.isLoaded(ContextModelCatalog.STANDARD) &&
                    engine.getCandidates().getOrNull(1) == "究"
            }
            assertEquals("就", engine.getCandidates().first())
            val visible = second.fetchSemanticsNode().config[androidx.compose.ui.semantics.SemanticsProperties.Text].joinToString { it.text }
            second.performTouchInput { up() }
            // Native selection clears the code before InputConnection posts the commit.
            // Await the first completed edit, then check its value independently.
            var committed = ""
            rule.waitUntil(5_000) {
                rule.runOnUiThread {
                    val editable = editor.text
                    if (android.view.inputmethod.BaseInputConnection.getComposingSpanStart(editable) < 0)
                        committed = editable.toString()
                }
                committed.isNotEmpty() && committed != "我研" && engine.getInput().isEmpty()
            }
            assertEquals("The word actually pressed must commit", "我研" + pressedWord, committed)
            assertTrue("The pressed row must remain visually stable: $visible", visible.contains(pressedWord))
        } finally {
            engine.clearQueuedComposition()
            engine.processKeyAndGetResult(0xff1b, 0)
            if (backedUp) assertTrue(engine.restoreUserDict(backup.absolutePath) >= 0)
            if (oldLongPress.toIntOrNull() != null) shell("settings put secure long_press_timeout $oldLongPress")
            else shell("settings delete secure long_press_timeout")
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
