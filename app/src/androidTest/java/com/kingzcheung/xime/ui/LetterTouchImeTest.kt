package com.kingzcheung.xime.ui

import android.content.Context
import android.os.ParcelFileDescriptor
import android.provider.Settings
import android.view.inputmethod.InputMethodManager
import android.widget.EditText
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.viewinterop.AndroidView
import androidx.test.platform.app.InstrumentationRegistry
import com.kingzcheung.xime.rime.RimeConfigHelper
import com.kingzcheung.xime.rime.RimeEngine
import com.kingzcheung.xime.settings.SettingsPreferences
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test

class LetterTouchImeTest {
    @get:Rule val rule = createAndroidComposeRule<ComponentActivity>()

    @Test fun tappingTheSharedEdgeCorrectsTheWordWithoutChangingTheTypedKeys() {
        assumeTrue(InstrumentationRegistry.getArguments().getString("disposableIme") == "true")
        val app = InstrumentationRegistry.getInstrumentation().targetContext
        val ime = "${app.packageName}/com.kingzcheung.xime.service.XimeInputMethodService"
        val previous = Settings.Secure.getString(app.contentResolver, Settings.Secure.DEFAULT_INPUT_METHOD)
        val enabled = shell("ime list -s").lineSequence().any { it == ime }
        val schema = SettingsPreferences.getCurrentSchema(app)
        val engine = RimeEngine.getInstance()
        lateinit var field: EditText
        try {
            assertTrue(runBlocking { RimeConfigHelper.prepareEngine(app) })
            assertTrue(engine.ensureSession())
            SettingsPreferences.setCurrentSchema(app, "rime_ice")
            assertTrue(engine.switchSchema("rime_ice"))
            engine.setOption("ascii_mode", false)
            shell("ime enable $ime")
            shell("ime set $ime")
            rule.setContent { AndroidView(factory = { EditText(it).also { editor -> field = editor } }, modifier = Modifier.fillMaxWidth()) }
            rule.runOnUiThread {
                field.requestFocus()
                (app.getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager)
                    .showSoftInput(field, InputMethodManager.SHOW_IMPLICIT)
            }
            rule.waitUntil(30_000) { rule.onAllNodesWithTag("qwerty-key:s").fetchSemanticsNodes().isNotEmpty() }
            for (c in "nihso") rule.onNodeWithTag("qwerty-key:$c").performTouchInput {
                click(if (c == 's') Offset(1f, center.y) else center)
            }
            rule.waitUntil(10_000) { engine.getInput() == "nihso" && engine.getCandidates().isNotEmpty() }
            assertEquals("你好", engine.getCandidates().first())
            rule.onNodeWithTag("bar-candidate:0").performTouchInput { click() }
            rule.waitUntil(5_000) { engine.getInput().isEmpty() }
            rule.runOnIdle { assertEquals("你好", field.text.toString()) }
        } finally {
            engine.clearQueuedComposition()
            SettingsPreferences.setCurrentSchema(app, schema)
            if (schema.isNotEmpty()) engine.switchSchema(schema)
            if (!previous.isNullOrBlank()) shell("ime set $previous")
            if (!enabled) shell("ime disable $ime")
        }
    }

    private fun shell(command: String) = ParcelFileDescriptor.AutoCloseInputStream(
        InstrumentationRegistry.getInstrumentation().uiAutomation.executeShellCommand(command)
    ).bufferedReader().use { it.readText() }
}
