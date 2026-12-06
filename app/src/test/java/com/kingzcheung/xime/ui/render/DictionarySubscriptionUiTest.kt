package com.kingzcheung.xime.ui.render

import android.graphics.Bitmap
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.unit.Density
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.kingzcheung.xime.settings.CellDictionaryState
import com.kingzcheung.xime.settings.DictionarySubscription
import com.kingzcheung.xime.settings.DictionarySubscriptionConfig
import com.kingzcheung.xime.settings.InstalledCellDictionary
import com.kingzcheung.xime.settings.SubscribedDictionary
import com.kingzcheung.xime.ui.settings.CellDictionarySettingsPanel
import com.kingzcheung.xime.ui.theme.XimeTheme
import com.kingzcheung.xime.viewmodel.CellDictionaryUiState
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.File

@RunWith(AndroidJUnit4::class)
// Robolectric #8460: width qualifiers loop dialog text-field measurement; phone widths are checked on device.
@Config(sdk = [34], application = android.app.Application::class, qualifiers = "h852dp-mdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class DictionarySubscriptionUiTest {
    @get:Rule val rule = createAndroidComposeRule<androidx.activity.ComponentActivity>()
    private val url = "https://source.test/words.dict.yaml"

    @Test fun addSourceIsReachableFromImportAndPassesTheValidatedConfig() {
        val saved = mutableListOf<DictionarySubscriptionConfig>()
        rule.setContent {
            XimeTheme {
                CellDictionarySettingsPanel(CellDictionaryUiState(busy = false), {}, {}, { _, _ -> }, {}, {}, {},
                    onSaveSubscription = { _, config -> saved += config })
            }
        }
        rule.onNodeWithTag("cell-dictionary-import").performClick()
        rule.onNodeWithText("添加词库来源").performClick()
        rule.onNodeWithTag("subscription-name").performTextInput("我的词库")
        rule.onNodeWithTag("subscription-url").performTextInput(url)
        rule.onNodeWithTag("subscription-format-hint").assertTextContains("TXT", substring = true)
        rule.onNodeWithTag("subscription-save").performClick()
        rule.runOnIdle {
            assertEquals(1, saved.size)
            assertEquals(url, saved.single().url)
            assertEquals("我的词库", saved.single().name)
            assertEquals(DictionarySubscription.FILE, saved.single().kind)
        }
    }

    @Test fun invalidAddressKeepsTheDialogOpenAndDoesNotSave() {
        var called = false
        rule.setContent {
            XimeTheme {
                CellDictionarySettingsPanel(CellDictionaryUiState(busy = false), {}, {}, { _, _ -> }, {}, {}, {},
                    onSaveSubscription = { _, _ -> called = true })
            }
        }
        rule.onNodeWithTag("cell-dictionary-import").performClick()
        rule.onNodeWithText("添加词库来源").performClick()
        rule.onNodeWithTag("subscription-url").performTextInput("file:///not-a-download")
        rule.onNodeWithTag("subscription-save").performClick()
        rule.onNodeWithText("请输入 HTTPS 词库链接").assertIsDisplayed()
        rule.onNodeWithTag("subscription-save").assertExists()
        rule.runOnIdle { assertFalse(called) }
    }

    @Test fun manifestEntriesAreFetchedIndividuallyAndSelectionsUseStableSourceKeys() {
        val entry = SubscribedDictionary("anime", "动漫词库", url)
        val source = DictionarySubscription("catalog", "我的清单", url, kind = DictionarySubscription.MANIFEST,
            entries = listOf(entry))
        val downloads = mutableListOf<Pair<String, String?>>()
        rule.setContent {
            XimeTheme {
                CellDictionarySettingsPanel(CellDictionaryUiState(CellDictionaryState(subscriptions = listOf(source)), busy = false),
                    {}, {}, { _, _ -> }, {}, {}, {}, onRefreshSubscription = { id, key -> downloads += id to key })
            }
        }
        rule.runOnIdle { assertTrue(downloads.isEmpty()) }
        rule.onNodeWithTag("subscription-catalog").performClick()
        rule.onNodeWithTag("subscription-entry-anime").assertIsDisplayed()
        rule.onNodeWithText("获取").performClick()
        rule.runOnIdle { assertEquals(listOf("catalog" to "anime"), downloads) }
    }

    @Test fun anUnappliedVersionDoesNotAppearAsADuplicateLocalDictionary() {
        val oldId = "local_" + "a".repeat(24)
        val newId = "local_" + "b".repeat(24)
        val source = DictionarySubscription("file", "订阅示例", url,
            entries = listOf(SubscribedDictionary("file", "订阅示例", url, dictionaryId = oldId, pendingDictionaryId = newId)))
        val dictionaries = CellDictionaryState(installed = listOf(
            InstalledCellDictionary(oldId, "订阅示例", "订阅词库", 5, sha256 = "old"),
            InstalledCellDictionary(newId, "订阅示例", "订阅词库", 6, sha256 = "new")),
            selected = setOf(oldId), applied = setOf(oldId), subscriptions = listOf(source))
        val selected = mutableListOf<Triple<String, String, Boolean>>()
        rule.setContent {
            XimeTheme {
                CellDictionarySettingsPanel(CellDictionaryUiState(dictionaries, busy = false), {}, {}, { _, _ -> }, {}, {}, {},
                    onSelectSubscription = { id, key, enabled -> selected += Triple(id, key, enabled) })
            }
        }
        rule.onAllNodesWithText("订阅示例").assertCountEquals(1)
        rule.onNodeWithText("更新待应用").assertIsDisplayed()
        rule.onNodeWithContentDescription("启用 订阅示例").performClick()
        rule.runOnIdle { assertEquals(listOf(Triple("file", "file", false)), selected) }
    }

    @Test fun renderSubscriptionPageAndDialogInBothThemes() {
        val output = System.getenv("CYIME_RENDER_OUT")
        assumeTrue(!output.isNullOrBlank())
        val dark = mutableStateOf(false)
        val scale = mutableStateOf(1f)
        val source = DictionarySubscription("demo", "我的常用词库", url,
            entries = listOf(SubscribedDictionary("file", "我的常用词库", url)))
        val state = CellDictionaryUiState(CellDictionaryState(subscriptions = listOf(source)), busy = false)
        rule.setContent {
            CompositionLocalProvider(LocalDensity provides Density(LocalDensity.current.density, scale.value)) {
                XimeTheme(darkTheme = dark.value) { CellDictionarySettingsPanel(state, {}, {}, { _, _ -> }, {}, {}, {}) }
            }
        }
        File(output!!).mkdirs()
        fun shot(name: String) {
            rule.waitForIdle()
            rule.runOnIdle {
                val view = android.view.inspector.WindowInspector.getGlobalWindowViews().last()
                val bitmap = Bitmap.createBitmap(view.width, view.height, Bitmap.Config.ARGB_8888)
                view.draw(android.graphics.Canvas(bitmap))
                File(output, name).outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
            }
        }
        for (theme in listOf(false, true)) {
            rule.runOnIdle { dark.value = theme }
            shot("subscriptions-${if (theme) "dark" else "light"}.png")
        }
        rule.onNodeWithTag("cell-dictionary-import").performClick()
        rule.onNodeWithText("添加词库来源").performClick()
        rule.onNodeWithTag("subscription-url").performTextInput(url)
        rule.runOnIdle { scale.value = 1.3f }
        shot("subscription-dialog-large-text.png")
    }

}
