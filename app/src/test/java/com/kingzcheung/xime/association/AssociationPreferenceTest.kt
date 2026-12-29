package com.kingzcheung.xime.association

import android.app.Application
import androidx.test.core.app.ApplicationProvider
import com.kingzcheung.xime.service.PredictionManager
import com.kingzcheung.xime.settings.IncognitoState
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class AssociationPreferenceTest {
    private val app get() = ApplicationProvider.getApplicationContext<Application>()

    @Before fun clean() { File(app.filesDir, "user_ngram_cache.json").delete() }

    private fun engine(): Pair<NgramFusionEngine, UserNgramCache> {
        val cache = UserNgramCache(app).apply { saveDelayMs = 600_000L }
        return NgramFusionEngine(app, cache).also { assertTrue(runBlocking { it.initialize() }) } to cache
    }

    @Test fun rejectingACommitRestoresOnlyItsObservationsEvenAfterSaving() = runBlocking {
        val (_, cache) = engine()
        val pairs = listOf("哈哈" to "哈哈", "哈哈" to "哈哈")
        fun type() {
            cache.recordInput("哈哈哈哈", "明天", "明天", pairs, "学校明天")
            cache.recordSelection("学校明天", "哈哈哈哈")
        }
        cache.recordInput("一二三四五六七八九十".repeat(10))
        type()
        val before = cache.snapshot()
        assertEquals(100, before.recentInputs.size)
        type()
        cache.save()
        assertTrue(cache.undoRejectedInput("哈哈哈哈"))
        assertFalse(cache.undoRejectedInput("哈哈哈哈"))
        assertEquals(before, cache.snapshot())
        cache.save()
        val restored = UserNgramCache(app)
        assertTrue(restored.initialize())
        assertEquals(before, restored.snapshot())
    }

    @Test fun rejectingOneOfThreeExplicitPicksRemovesTheGlobalBoostOnly() {
        val (_, cache) = engine()
        fun pick() {
            cache.recordInput("喵", "上好", "早上好")
            cache.recordSelection("早上好", "喵")
        }
        repeat(2) { pick() }
        val before = cache.snapshot()
        pick()
        assertEquals("喵", cache.frequentSingles())
        assertTrue(cache.undoRejectedInput("喵"))
        assertEquals("", cache.frequentSingles())
        assertEquals(before, cache.snapshot())
        assertEquals("喵", cache.compositionChoices("早上好", true).single().text)
    }

    @Test fun partialStaleAndReplacedInputsCannotRollBackAnEarlierCommit() = runBlocking {
        val (_, cache) = engine()
        cache.recordInput("你好")
        cache.recordInput("谢谢")
        val before = cache.snapshot()
        assertFalse(cache.undoRejectedInput("你好"))
        assertFalse(cache.undoRejectedInput("谢"))
        assertEquals(before, cache.snapshot())
        cache.recordInput("你好，", "谢谢", "谢谢")
        assertTrue(cache.undoRejectedInput("你好"))
        assertEquals(before, cache.snapshot())
        cache.recordInput("你好")
        cache.endInputUndo()
        assertFalse(cache.undoRejectedInput("你好"))
        cache.recordInput("谢谢")
        cache.importData(before)
        assertFalse(cache.undoRejectedInput("谢谢"))
        assertEquals(before, cache.snapshot())
    }

    @Test fun explicitSingleCharacterChoicesOvercomeUnrelatedSuffixHistoryAndSurviveReload() = runBlocking {
        val (engine, cache) = engine()
        repeat(64) {
            engine.recordUserInput("晚上好")
            engine.recordUserInput("啊", "晚上好", "晚上好")
        }
        assertNotEquals("喵", engine.fuseCandidates("早上好", true).first().text)
        repeat(3) {
            engine.recordUserInput("早上好")
            engine.recordUserInput("喵", "早上好", "早上好")
            engine.recordSelection("早上好", "喵")
        }
        assertEquals("喵", engine.fuseCandidates("早上好", true).first().text)
        assertTrue(cache.selectedCandidates("晚上好").isEmpty())
        assertEquals("啊", engine.fuseCandidates("晚上好", true).first().text)
        engine.saveCache()
        val (restored, restoredCache) = this@AssociationPreferenceTest.engine()
        assertEquals("喵", restored.fuseCandidates("早上好", true).first().text)
        assertEquals(cache.snapshot().selections, restoredCache.snapshot().selections)
    }

    @Test fun repeatedSingleCharacterChoicesAreSharedWithoutPromotingWholePhrasesOrIsolatedTaps() {
        val prefs = AssociationPreferences()
        repeat(2) { prefs.record("前文", "妙") }
        assertEquals("", prefs.frequentSingles())
        prefs.record("前文", "妙")
        assertEquals("妙", prefs.frequentSingles())
        assertTrue(prefs.undo("妙"))
        assertEquals("", prefs.frequentSingles())
        for (context in listOf("你好", "今天", "看到")) prefs.record(context, "猫")
        repeat(4) { prefs.record("天气", "真好") }
        assertEquals("猫", prefs.frequentSingles())
        assertTrue(prefs.forComposition("另一个前文", true).none { it.text == "猫" })
        val restored = AssociationPreferences()
        restored.replaceWith(prefs.entries())
        assertEquals("猫", restored.frequentSingles())
        assertTrue(restored.forget("猫"))
        assertEquals("", restored.frequentSingles())
        repeat(3) { prefs.record("天气", "晴") }
        assertTrue("晴" in prefs.frequentSingles())
        repeat(3) { prefs.record("天气", "阴") }
        assertTrue("晴" in prefs.frequentSingles())
        assertTrue("阴" in prefs.frequentSingles())
        assertTrue(prefs.frequentSingles().indexOf("阴") < prefs.frequentSingles().indexOf("晴"))
        assertEquals("阴", prefs.forComposition("天气", true).first().text)
        assertTrue(prefs.forComposition("天气", true).any { it.text == "晴" })
        val saved = PersonalLearningData(selections = prefs.entries())
        val copy = AssociationPreferences()
        copy.replaceWith(PersonalLearningData.decode(saved.encode()).selections)
        assertEquals(prefs.frequentSingles(), copy.frequentSingles())
    }

    @Test fun explicitChoicesUndoAndForgetOnlyTheMatchingHistory() {
        val p = AssociationPreferences()
        repeat(3) {
            p.record("早上好", "喵")
            p.record("晚上好", "喵")
        }
        val before = p.entries()
        p.record("晚上好", "妙")
        assertTrue(p.undo("妙"))
        assertEquals(before, p.entries())
        assertFalse(p.undo("妙"))
        assertTrue(p.forget("喵", "早上好"))
        assertTrue(p.predict("早上好").isEmpty())
        assertEquals("喵", p.predict("晚上好").single().text)
        assertTrue(p.forget("喵"))
        assertTrue(p.entries().isEmpty())
        assertFalse(p.undo("喵"))
    }

    @Test fun changingTheSelectionReplacesTheRecentPreferenceWithoutPinning() {
        val (engine, _) = engine()
        repeat(32) { engine.recordSelection("早上好", "喵") }
        assertEquals("喵", engine.fuseCandidates("早上好", true).first().text)
        repeat(3) { engine.recordSelection("早上好", "呀") }
        assertEquals("呀", engine.fuseCandidates("早上好", true).first().text)
    }

    @Test fun selectionsKeepSentenceBoundariesAndSupplementaryCharacters() {
        val preferences = AssociationPreferences()
        assertTrue(preferences.record("之前的话，早上好", "喵"))
        assertEquals("喵", preferences.predict("早上好").single().text)
        assertTrue(preferences.predict("晚上好").isEmpty())
        val context = "𠀀".repeat(30) + "好"
        val key = AssociationPreferences.contextKey(context)
        assertEquals(24, key.codePointCount(0, key.length))
        assertTrue(preferences.record(context, "😀"))
        assertEquals("😀", preferences.predict(context).single().text)
        assertFalse(preferences.record("", "喵"))
        assertFalse(preferences.record("早上好", "？"))
    }

    @Test fun compositionRequiresRepeatedPicksAndRespectsBoundariesAndNewChoices() {
        val prefs = AssociationPreferences()
        fun choices(prefix: String) = prefs.forComposition(prefix, true).map { it.text }
        prefs.record("早上好", "喵")
        assertTrue(choices("早上好").isEmpty())
        repeat(7) { prefs.record("早上好", "喵") }
        assertEquals(listOf("喵"), choices("大家早上好"))
        assertEquals(listOf("喵"), choices("昨天，早上好"))
        assertTrue(choices("早上好，").isEmpty())
        assertTrue(choices("晚上好").isEmpty())
        repeat(4) { prefs.record("好", "吗") }
        assertEquals(listOf("吗"), choices("好"))
        assertTrue(choices("晚上好").isEmpty())
        repeat(3) { prefs.record("早上好", "呀") }
        assertEquals("呀", choices("早上好").first())
        repeat(3) { prefs.record("早上好", "hello") }
        assertFalse("hello" in choices("早上好"))
    }

    @Test fun nativePicksSharePreferencesWithoutLearningDraftsOrDuplicateObservations() = runBlocking {
        AssociationManager.release()
        AssociationManager.importLearningData(app, PersonalLearningData(), false)
        assertTrue(AssociationManager.initialize(app))
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        try {
            val prediction = PredictionManager(app, scope, {})
            fun type(text: String, before: String) {
                prediction.committedToEditor(text, before + text)
                prediction.recordInput(text)
                prediction.recordPinyinSelection(text)
            }
            repeat(3) {
                prediction.clearCommittedText()
                type("小猫", "别的应用粘贴的")
                type("叫", "别的应用粘贴的小猫")
            }
            val rows = AssociationManager.learningData(app).selections
            assertEquals(listOf(AssociationPreference("小猫", "叫", 2.3125f)), rows)
            assertEquals("叫", AssociationManager.compositionChoices("小猫").first().text)
            repeat(3) {
                prediction.clearCommittedText()
                type("喵", "小猫")
            }
            assertEquals("喵", AssociationManager.compositionChoices("小猫").first().text)
            val before = AssociationManager.learningData(app).selections
            IncognitoState.manual = true
            type("咪", "小猫")
            assertTrue(AssociationManager.compositionChoices("小猫").isEmpty())
            assertEquals(before, AssociationManager.learningData(app).selections)
        } finally {
            IncognitoState.manual = false
            scope.cancel()
            AssociationManager.release()
        }
    }

    @Test fun selectionsRoundTripAndOldFilesRemainCompatible() {
        val original = PersonalLearningData(selections = listOf(AssociationPreference("早上好", "喵", 1.75f)))
        assertEquals(original, PersonalLearningData.decode(original.encodeForEditing()))
        assertEquals(original, original.mergedWith(original))
        val legacy = JSONObject(original.encode()).apply {
            getJSONArray("selections").getJSONObject(0).remove("picks")
        }.toString()
        assertEquals(original, PersonalLearningData.decode(legacy))
        val old = JSONObject(original.encode()).apply { remove("selections") }.toString()
        assertTrue(PersonalLearningData.decode(old).selections.isEmpty())
        val invalid = JSONObject(original.encode()).apply {
            getJSONArray("selections").getJSONObject(0).put("weight", -1)
        }.toString()
        assertThrows(IllegalArgumentException::class.java) { PersonalLearningData.decode(invalid) }
    }

    @Test fun acceptedCommitIsRequiredAndIncognitoNeverAddsSelectionPreferences() = runBlocking {
        AssociationManager.release()
        AssociationManager.importLearningData(app, PersonalLearningData(), false)
        assertTrue(AssociationManager.initialize(app))
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        try {
            val prediction = PredictionManager(app, scope, {})
            prediction.committedToEditor("草稿前文", "草稿前文") // paste, no matching recordInput
            prediction.committedToEditor("字", "草稿前文字")
            prediction.recordInput("字")
            assertNull(prediction.recordAssociationSelection("草稿前文", "字"))
            assertTrue(AssociationManager.learningData(app).selections.isEmpty())
            prediction.clearCommittedText()
            prediction.committedToEditor("早上好", "早上好")
            prediction.recordInput("早上好")
            prediction.recordAssociationSelection("早上好", "喵")
            assertTrue(AssociationManager.learningData(app).selections.isEmpty())
            prediction.committedToEditor("喵", "早上好喵")
            prediction.recordInput("喵")
            prediction.recordAssociationSelection("早上好", "喵")
            val saved = AssociationManager.learningData(app).selections
            assertEquals(listOf(AssociationPreference("早上好", "喵", 1f)), saved)
            prediction.recordAssociationSelection("别处", "喵")
            IncognitoState.manual = true
            prediction.recordAssociationSelection("早上好", "喵")
            assertEquals(saved, AssociationManager.learningData(app).selections)
        } finally {
            IncognitoState.manual = false
            scope.cancel()
            AssociationManager.release()
        }
    }
}
