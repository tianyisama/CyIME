package com.kingzcheung.xime.rime

import androidx.test.platform.app.InstrumentationRegistry
import com.kingzcheung.xime.association.AssociationManager
import com.kingzcheung.xime.association.PersonalLearningData
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test

class ContinuationChoiceTest {
    @Test fun learnedPicksOnlyPromoteNativeMatchesAndRespectPins() = runBlocking {
        assumeTrue(InstrumentationRegistry.getArguments().getString("disposableIme") == "true")
        val app = InstrumentationRegistry.getInstrumentation().targetContext
        assertTrue(RimeConfigHelper.prepareEngine(app))
        val engine = RimeEngine.getInstance()
        assertTrue(engine.ensureSession())
        assertTrue(engine.switchSchema("rime_ice"))
        engine.setOption("ascii_mode", false)
        engine.setIncognito(false)
        assertTrue(AssociationManager.initialize(app))
        AssociationManager.importLearningData(app, PersonalLearningData(), false)
        fun menu(prefix: String?, code: String): List<String> {
            engine.clearQueuedComposition()
            code.forEach { engine.processQueuedLetterKeyAndGetResult(it.code, 0, prefix) }
            return engine.getAllCandidates(200).map { it.text }
        }
        val before = menu("早上好", "m")
        val other = menu("晚上好", "m")
        val wrong = menu("早上好", "ma")
        val pinned = other.first { it != "喵" }
        try {
            repeat(4) { AssociationManager.recordSelection("早上好", "喵") }
            val after = menu("早上好", "m")
            assertEquals("喵", after.first())
            assertEquals(before.sorted(), after.sorted())
            assertEquals("喵", menu("还有，早上好", "miao").first())
            repeat(3) { AssociationManager.recordSelection("机房", "宕") }
            assertEquals("宕", menu("机房", "d").first())
            assertEquals("宕", menu("机房", "dang").first())
            repeat(3) { AssociationManager.recordSelection("下一", "行") }
            assertEquals("行", menu("下一", "hang").first())
            assertEquals("行", menu("下一", "xing").first())
            assertEquals(other, menu("晚上好", "m"))
            assertEquals(wrong, menu("早上好", "ma"))
            assertFalse(menu("早上好。", "m").first() == "喵")
            assertFalse(menu(null, "m").first() == "喵")
            engine.setIncognito(true)
            assertFalse(menu("早上好", "m").first() == "喵")
            engine.setIncognito(false)
            assertTrue(engine.pinCode("m", pinned, 1))
            assertEquals(pinned, menu("早上好", "m").first())
            assertTrue(engine.unpinCode("m", pinned))
            assertEquals("喵", menu("早上好", "m").first())
            assertTrue(engine.selectCandidateByGlobalIndex(0))
            assertEquals("喵", engine.getProcessResult(true).committedText)
        } finally {
            engine.clearQueuedComposition()
            engine.setIncognito(false)
            engine.unpinCode("m", pinned)
        }
    }

    @Test fun actualPicksUseTheTypedContextWithoutReplacingUnrelatedHomophones() = runBlocking {
        assumeTrue(InstrumentationRegistry.getArguments().getString("disposableIme") == "true")
        val app = InstrumentationRegistry.getInstrumentation().targetContext
        assertTrue(RimeConfigHelper.prepareEngine(app))
        val engine = RimeEngine.getInstance()
        assertTrue(engine.ensureSession())
        assertTrue(engine.switchSchema("rime_ice"))
        engine.setOption("ascii_mode", false)
        engine.setIncognito(false)
        assertTrue(AssociationManager.initialize(app))
        val original = AssociationManager.learningData(app)
        AssociationManager.importLearningData(app, PersonalLearningData(), false)
        fun menu(prefix: String, code: String = "miao"): List<String> {
            engine.clearQueuedComposition()
            code.forEach { engine.processQueuedLetterKeyAndGetResult(it.code, 0, prefix) }
            return engine.getAllCandidates(200).map { it.text }
        }
        try {
            val empty = menu("").first()
            val sibling = menu("晚上好").first()
            val wanted = listOf("喵", "妙", "秒", "苗").first { it != empty && it != sibling && it in menu("早上好") }
            repeat(3) {
                engine.noteTypedText("早上好")
                val at = menu("早上好").indexOf(wanted)
                assertTrue(at >= 0)
                val result = engine.selectCandidateAtRevision(at, engine.currentCandidateRevision(), global = true)
                assertEquals(wanted, result?.committedText)
                engine.noteTypedText(wanted)
                AssociationManager.recordSelection("早上好", wanted)
            }
            assertEquals(wanted, menu("早上好").first())
            assertEquals(wanted, menu("早上好", "m").first())
            val blankMenu = menu("")
            val siblingMenu = menu("晚上好")
            assertEquals(empty, blankMenu.first())
            assertEquals(sibling, siblingMenu.first())
            assertTrue("$wanted absent from blank top three: "+blankMenu.take(6), blankMenu.indexOf(wanted) in 0..2)
            assertTrue("$wanted absent from other top three: "+siblingMenu.take(6), siblingMenu.indexOf(wanted) in 0..2)
            assertFalse(menu("", "m").take(3).contains(wanted))
            repeat(3) { AssociationManager.recordSelection("早上好", "卿") }
            assertEquals(wanted, menu("早上好").first())
            assertTrue(menu("").indexOf(wanted) in 0..2)
            assertTrue(menu("晚上好", "qing").indexOf("卿") in 0..2)
            assertTrue(AssociationManager.forgetWord(wanted))
            assertFalse(wanted in menu("").take(3))
        } finally {
            engine.clearQueuedComposition()
            AssociationManager.importLearningData(app, original, false)
        }
    }

    @Test fun partialChoiceUsesConfirmedTextWithoutCommittingOrChangingTheEditorContext() = runBlocking {
        assumeTrue(InstrumentationRegistry.getArguments().getString("disposableIme") == "true")
        val app = InstrumentationRegistry.getInstrumentation().targetContext
        assertTrue(RimeConfigHelper.prepareEngine(app))
        val engine = RimeEngine.getInstance()
        assertTrue(engine.ensureSession())
        assertTrue(engine.switchSchema("rime_ice"))
        engine.setOption("ascii_mode", false)
        engine.setIncognito(false)
        assertTrue(AssociationManager.initialize(app))
        AssociationManager.importLearningData(app, PersonalLearningData(), false)
        val code = "zaoshanghaomiao"
        fun choose(prefix: String?, global: Boolean): List<String> {
            engine.clearQueuedComposition()
            code.forEach { engine.processQueuedLetterKeyAndGetResult(it.code, 0, prefix) }
            val index = if (global) engine.getAllCandidates(200).indexOfFirst { it.text == "早上好" }
                else engine.getCandidates().indexOf("早上好")
            assertTrue("prefix absent (global=$global)", index >= 0)
            val result = checkNotNull(engine.selectCandidateAtRevision(index, engine.currentCandidateRevision(), global))
            assertEquals("", result.committedText)
            assertEquals(code, result.inputText)
            assertEquals("早上好", engine.readPinyinEditSnapshot()[3])
            return result.candidates.map { it.text }
        }
        try {
            val baseline = choose("", global = true).first()
            val target = if (baseline == "喵") "秒" else "喵"
            repeat(4) { AssociationManager.recordSelection("今天早上好", target) }
            assertEquals(target, choose("今天", global = false).first())
            assertEquals(baseline, choose("", global = true).first())
            repeat(4) { AssociationManager.recordSelection("早上好", target) }
            assertEquals(target, choose("", global = true).first())
            val previous = engine.currentCandidateRevision()
            assertEquals("", engine.deleteCompositionAndGetResult().committedText)
            assertEquals("", engine.readPinyinEditSnapshot()[3])
            assertNull(engine.selectCandidateAtRevision(0, previous))
            assertEquals(baseline, choose(null, global = false).first())
            engine.setIncognito(true)
            assertEquals(baseline, choose("", global = true).first())
            engine.setIncognito(false)
            assertEquals(target, choose("", global = false).first())
            val committed = engine.selectCandidateAtRevision(0, engine.currentCandidateRevision(), global = true)
            assertEquals("早上好$target", committed?.committedText)
            assertTrue(engine.getInput().isEmpty())
        } finally {
            engine.clearQueuedComposition()
            engine.setIncognito(false)
            AssociationManager.importLearningData(app, PersonalLearningData(), false)
        }
    }
}
