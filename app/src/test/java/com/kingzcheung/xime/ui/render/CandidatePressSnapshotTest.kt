package com.kingzcheung.xime.ui.render

import android.app.Application
import android.content.Context
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onChild
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.unit.dp
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.kingzcheung.xime.ui.keyboard.CandidateBar
import com.kingzcheung.xime.ui.keyboard.CandidateEntry
import com.kingzcheung.xime.ui.keyboard.CandidatePage
import com.kingzcheung.xime.ui.keyboard.CandidatePageCallbacks
import com.kingzcheung.xime.ui.keyboard.CandidatePageState
import com.kingzcheung.xime.ui.keyboard.CandidateBarCallbacks
import com.kingzcheung.xime.ui.keyboard.CandidateBarState
import com.kingzcheung.xime.ui.keyboard.CandidateBarVisuals
import com.kingzcheung.xime.ui.theme.KeyboardThemes
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(AndroidJUnit4::class)
@Config(sdk = [34], application = Application::class, qualifiers = "w900dp-h1400dp-hdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class CandidatePressSnapshotTest {
    @get:Rule val rule = createAndroidComposeRule<ComponentActivity>()
    @Before fun prepare() {
        val app = ApplicationProvider.getApplicationContext<Context>()
        KeyboardThemes.initFromConfig(app)
        com.kingzcheung.xime.ui.keyboard.AppFonts.initialize(app)
    }

    private fun tap(reorder: Boolean, invalidate: Boolean = false, remove: Boolean = false) {
        val rows = mutableStateOf(listOf("你们", "他们", "我们", "她们", "它们", "你俩", "他俩", "我俩", "大家", "个人"))
        val selected = mutableListOf<String>()
        val code = mutableStateOf("tamen")
        rule.setContent {
            Box(Modifier.width(400.dp).height(44.dp)) {
                CandidateBar(state = CandidateBarState.ChineseCandidates(rows.value, inputText = code.value, hasMore = true),
                    visuals = CandidateBarVisuals(Color.White, Color.Black, Color.Gray),
                    callbacks = CandidateBarCallbacks(onCandidateSelect = { selected += rows.value[it] }),
                    showPreeditPreview = false, modifier = Modifier.fillMaxWidth())
            }
        }
        val cell = rule.onNodeWithTag("bar-candidate:1", useUnmergedTree = true)
        cell.performTouchInput { down(center) }
        if (reorder) rule.runOnIdle { rows.value = rows.value.toMutableList().apply { set(1, "我们");set(2, "他们") } }
        if (invalidate) rule.runOnIdle { code.value = "women" }
        if (remove) rule.runOnIdle { rows.value = rows.value.map { if (it == "他们") "大家" else it } }
        rule.waitForIdle()
        if (!invalidate) rule.onNodeWithTag("bar-candidate:1").assertTextContains("他们", substring = true)
        cell.performTouchInput { up() }
        rule.runOnIdle {
            assertEquals("The word pressed before reranking must be retained", if (invalidate || remove) emptyList<String>() else listOf("他们"), selected)
        }
    }
    @Test fun newInputCancelsTheOldPress() { tap(true, invalidate = true) }
    @Test fun aMissingCandidateIsNeverReplacedByItsOldSlot() { tap(true, remove = true) }
    @Test fun unchangedCandidateIsSelected() { tap(false) }
    @Test fun candidatePressedBeforeReorderingKeepsItsIdentity() { tap(true) }

    @Test fun expandedCandidateKeepsItsDownTimeWordAndRevision() {
        val revision = mutableStateOf(1L)
        val selected = mutableListOf<Pair<Long, String>>()
        rule.setContent {
            val current = revision.value
            val entries = listOf(CandidateEntry(if (current == 1L) "点点你的" else "电电你的", globalIndex = 8))
            Box(Modifier.width(400.dp).height(260.dp)) {
                CandidatePage(
                    CandidatePageState(candidates = entries, engineRevision = current,
                        backgroundColor = Color.White, textColor = Color.Black, selectionOwner = "diandiannide"),
                    CandidatePageCallbacks(onCandidateSelect = { selected += current to it.text })
                )
            }
        }
        val cell = rule.onNodeWithTag("expanded-candidate:8")
        cell.performTouchInput { down(center) }
        rule.runOnIdle { revision.value = 2L }
        rule.waitForIdle()
        cell.onChild().assertTextContains("点点你的", substring = true)
        cell.performTouchInput { up() }
        rule.runOnIdle { assertEquals(listOf(1L to "点点你的"), selected) }
    }
}
