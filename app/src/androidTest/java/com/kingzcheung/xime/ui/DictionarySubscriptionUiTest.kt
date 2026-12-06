package com.kingzcheung.xime.ui

import android.graphics.Bitmap
import androidx.compose.runtime.*
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.unit.Density
import androidx.test.platform.app.InstrumentationRegistry
import com.kingzcheung.xime.model.ContextModelCatalog
import com.kingzcheung.xime.model.ContextPrediction
import com.kingzcheung.xime.settings.*
import com.kingzcheung.xime.ui.settings.CellDictionarySettingsPanel
import com.kingzcheung.xime.ui.settings.ModelLocalContent
import com.kingzcheung.xime.ui.theme.XimeTheme
import com.kingzcheung.xime.viewmodel.CellDictionaryUiState
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import java.io.File

class DictionarySubscriptionUiTest {
    @get:Rule val rule = createComposeRule()

    private fun screenshot(name: String) {
        rule.waitForIdle()
        InstrumentationRegistry.getInstrumentation().uiAutomation.waitForIdle(100, 3000)
        val target = File(InstrumentationRegistry.getInstrumentation().targetContext.getExternalFilesDir("test-results"), name)
        target.parentFile!!.mkdirs()
        val bitmap = InstrumentationRegistry.getInstrumentation().uiAutomation.takeScreenshot()
        target.outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
        bitmap.recycle()
    }

    @Test fun fileAndManifestCanBeAddedAtPhoneWidthWithLargeText() {
        val saved = mutableListOf<DictionarySubscriptionConfig>()
        var dark by mutableStateOf(false)
        var scale by mutableFloatStateOf(1f)
        rule.setContent {
            val density = LocalDensity.current.density
            CompositionLocalProvider(LocalDensity provides Density(density, scale)) {
                XimeTheme(darkTheme = dark) {
                    CellDictionarySettingsPanel(CellDictionaryUiState(busy = false), {}, {}, { _, _ -> }, {}, {}, {},
                        onSaveSubscription = { _, config -> saved += config })
                }
            }
        }
        for (index in 0..1) {
            rule.runOnIdle { dark = index == 1; scale = if (dark) 1.3f else 1f }
            rule.onNodeWithTag("cell-dictionary-import").performClick()
            rule.onNodeWithText("添加词库来源").performClick()
            rule.onNodeWithTag("subscription-name").performTextInput("测试词库")
            rule.onNodeWithTag("subscription-url").performTextInput("https://source.test/words")
            if (index == 1) {
                rule.onNodeWithText("文件直链").performClick()
                rule.onNodeWithText("词库清单").performClick()
            }
            rule.onNodeWithTag("subscription-format-hint").performScrollTo().assertIsDisplayed()
                .assertTextContains(if (index == 0) "TXT" else "JSON / YAML", substring = true)
            screenshot("subscription-dialog-$index.png")
            rule.onNodeWithTag("subscription-save").assertIsDisplayed().performClick()
        }
        rule.runOnIdle { assertEquals(listOf(DictionarySubscription.FILE, DictionarySubscription.MANIFEST), saved.map { it.kind }) }
    }

    @Test fun modelChoicesAreAvailableInTheExistingSettingsStyle() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val previous = ContextPrediction.selected(context)
        ContextPrediction.select(context, ContextPrediction.NATIVE)
        try {
            rule.setContent { XimeTheme { ModelLocalContent(onBack = {}) } }
            rule.onNodeWithTag("context-model-native").assertIsSelected()
            rule.onNodeWithTag("context-model-${ContextModelCatalog.LIGHT}").assertIsDisplayed()
            rule.onNodeWithTag("context-model-${ContextModelCatalog.STANDARD}").assertIsDisplayed()
            screenshot("context-model-settings.png")
        } finally { ContextPrediction.select(context, previous) }
    }
}
