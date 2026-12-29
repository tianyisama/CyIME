package com.kingzcheung.xime.ui

import android.content.Context
import android.os.ParcelFileDescriptor
import android.provider.Settings
import android.view.inputmethod.BaseInputConnection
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
import java.io.File

/** Combined PRs only. Real keyboard taps, an actual editor, smart ranking and personal history. */
class RetypeAfterDeleteImeTest {
    @get:Rule val rule = createAndroidComposeRule<ComponentActivity>()

    @Test fun sameSpellingAvoidsTwoDeletedChoicesWithoutLosingTheLearnedPreference(): Unit = runBlocking {
        val args = InstrumentationRegistry.getArguments()
        assumeTrue(args.getString("disposableIme") == "true" && args.getString("contextModels") == "true")
        val app = InstrumentationRegistry.getInstrumentation().targetContext
        val previous = Settings.Secure.getString(app.contentResolver, Settings.Secure.DEFAULT_INPUT_METHOD)
        val ime = "${app.packageName}/com.kingzcheung.xime.service.XimeInputMethodService"
        val enabled = shell("ime list -s").lineSequence().any { it == ime }
        val input = app.getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager
        val engine = RimeEngine.getInstance()
        val settings = SettingsPreferences
        val oldModel = ContextPrediction.selected(app)
        val oldSchema = settings.getCurrentSchema(app)
        val oldDelete = settings.isDeleteSkipsAssociation(app)
        val oldReject = settings.isUnlearnRejectedCommit(app)
        val oldRecovery = settings.isDeleteRecovery(app)
        val oldPrediction = settings.isSmartPredictionEnabled(app)
        val backup = File(app.cacheDir, "before-retyping.userdb.txt")
        var backedUp = false
        var original: PersonalLearningData? = null
        var ascii = false
        val prefix = "早上好"
        val learned = "喵"
        lateinit var editor: EditText

        fun visible(tag: String) = rule.onAllNodesWithTag(tag).fetchSemanticsNodes().isNotEmpty()
        fun type(keys: String, expected: String = keys): List<String> {
            for (letter in keys) rule.onNodeWithTag("qwerty-key:$letter").performTouchInput { click() }
            rule.waitUntil(5_000) { engine.getInput() == expected && visible("bar-candidate:0") }
            Thread.sleep(650) // allow the real pause correction and model callback to finish
            return engine.getCandidates().take(5)
        }
        fun awaitText(value: String) {
            rule.waitUntil(5_000) {
                engine.getInput().isEmpty() && rule.runOnUiThread {
                    BaseInputConnection.getComposingSpanStart(editor.text) < 0 && editor.text.toString() == value
                }
            }
        }
        fun pick(index: Int, word: String, expected: String) {
            rule.onNodeWithTag("bar-candidate:$index").assertTextContains(word, substring = true)
                .performTouchInput { click() }
            awaitText(expected)
        }
        fun erase() {
            rule.onNodeWithContentDescription("删除", useUnmergedTree = true).performTouchInput { click() }
            awaitText(prefix)
        }
        fun preference() = AssociationManager.compositionChoices(prefix, repeatedOnly = false)
            .singleOrNull { it.text == learned }

        try {
            settings.setSmartPredictionEnabled(app, true)
            settings.setUnlearnRejectedCommit(app, true)
            settings.setDeleteSkipsAssociation(app, true)
            settings.setDeleteRecovery(app, false)
            assertTrue(RimeConfigHelper.prepareEngine(app))
            assertTrue(engine.ensureSession())
            ascii = engine.isAsciiMode()
            settings.setCurrentSchema(app, "rime_ice")
            assertTrue(engine.switchSchema("rime_ice"))
            engine.setOption("ascii_mode", false)
            backedUp = engine.exportUserDict(backup.absolutePath)
            assertTrue(backedUp)
            assertTrue(AssociationManager.initialize(app))
            original = AssociationManager.learningData(app)
            AssociationManager.importLearningData(app, PersonalLearningData(), false)
            repeat(3) { AssociationManager.recordSelection(prefix, learned) }
            ContextPrediction.select(app, ContextPrediction.SMART)
            shell("ime enable $ime")
            shell("ime set $ime")
            rule.setContent {
                AndroidView(factory = { EditText(it).also { field -> editor = field } },
                    modifier = Modifier.fillMaxWidth().height(100.dp))
            }
            rule.runOnUiThread {
                editor.requestFocus()
                input.showSoftInput(editor, InputMethodManager.SHOW_IMPLICIT)
            }
            rule.waitUntil(30_000) { visible("qwerty-key:m") && ModelRuntime.isLoaded(ContextModelCatalog.STANDARD) }
            assertEquals(prefix, type("zaoshanghao").first())
            pick(0, prefix, prefix)
            val before = requireNotNull(preference())
            assertEquals(3, before.picks)
            assertEquals(learned, type("miao").first())
            pick(0, learned, prefix + learned)
            rule.waitUntil(2_000) { preference()?.picks == before.picks + 1 }
            erase()
            rule.waitUntil(2_000) { preference() == before }

            // A different input code must still benefit from the same long-term preference.
            assertEquals(learned, type("m").first())
            val once = type("iao", "miao")
            assertTrue("Deleted choice must move behind a real alternative: $once", once.indexOf(learned) in 1..2)
            val other = once.first()
            pick(0, other, prefix + other)
            erase()
            val twice = type("miao")
            assertFalse("The two rejected choices must not alternate: $twice", twice.first() in setOf(learned, other))
            assertTrue("Both choices must remain available: $twice", twice.containsAll(listOf(learned, other)))
            assertEquals(before, preference())
            pick(twice.indexOf(learned), learned, prefix + learned)
            rule.waitUntil(2_000) { preference()?.picks == before.picks + 1 }
        } finally {
            engine.clearQueuedComposition()
            if (backedUp) {
                engine.processKeyAndGetResult(0xff1b, 0)
                assertTrue(engine.restoreUserDict(backup.absolutePath) >= 0)
            }
            original?.let { AssociationManager.importLearningData(app, it, false) }
            settings.setSmartPredictionEnabled(app, oldPrediction)
            settings.setUnlearnRejectedCommit(app, oldReject)
            settings.setDeleteSkipsAssociation(app, oldDelete)
            settings.setDeleteRecovery(app, oldRecovery)
            ContextPrediction.select(app, oldModel)
            settings.setCurrentSchema(app, oldSchema)
            if (oldSchema.isNotEmpty()) engine.switchSchema(oldSchema)
            engine.setOption("ascii_mode", ascii)
            if (!previous.isNullOrBlank()) shell("ime set $previous")
            if (!enabled) shell("ime disable $ime")
        }
    }

    private fun shell(command: String) = ParcelFileDescriptor.AutoCloseInputStream(
        InstrumentationRegistry.getInstrumentation().uiAutomation.executeShellCommand(command)
    ).bufferedReader().use { it.readText() }
}
