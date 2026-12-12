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
}
