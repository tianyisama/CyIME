package com.kingzcheung.xime.service

import com.kingzcheung.xime.handwriting.StrokePoint
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** 笔直接写在输入框里，认完一个字等 1.5 秒再结束手写（#1202）。 */
@OptIn(ExperimentalCoroutinesApi::class)
class StylusFollowUpTest {
    private fun line(vararg xy: Pair<Float, Float>) = xy.map { StrokePoint(it.first, it.second, 0L, pen = true) }

    /** 一个 100×100 的「十」，左上角在 (300, 300)。 */
    private val character = listOf(line(300f to 350f, 400f to 350f), line(350f to 300f, 350f to 400f))

    @Test fun `handwriting ends only after the wait`() = runTest {
        var finished = 0
        val followUp = StylusFollowUp(this)
        followUp.wait(character, writing = { false }) { finished++ }
        advanceTimeBy(1499); runCurrent()
        assertEquals(0, finished)
        advanceTimeBy(1); runCurrent()
        assertEquals(1, finished)
    }

    @Test fun `writing on keeps it open and the next character starts the wait again`() = runTest {
        var finished = 0
        var writing = false
        val followUp = StylusFollowUp(this)
        followUp.wait(character, { writing }) { finished++ }
        advanceTimeBy(1000); writing = true
        advanceTimeBy(1000); runCurrent()
        assertEquals(0, finished)
        writing = false
        followUp.wait(character, { writing }) { finished++ }
        advanceTimeBy(1000)
        followUp.wait(character, { writing }) { finished++ }
        advanceTimeBy(1499); runCurrent()
        assertEquals(0, finished)
        advanceTimeBy(1); runCurrent()
        assertEquals(1, finished)
    }

    @Test fun `ended by the system does not finish the next field`() = runTest {
        var finished = 0
        val followUp = StylusFollowUp(this)
        followUp.wait(character, { false }) { finished++ }
        followUp.cancel()
        advanceTimeBy(5000); runCurrent()
        assertEquals(0, finished)
    }

    @Test fun `a lone dot far away is a tap, near or part of a character is writing`() = runTest {
        val followUp = StylusFollowUp(this)
        val farDot = line(900f to 900f, 902f to 901f)
        assertFalse("没在等下一个字时照常认", followUp.isTapElsewhere(listOf(farDot), 2f))
        followUp.wait(character, { false }) {}
        assertTrue(followUp.isTapElsewhere(listOf(farDot), 2f))
        assertFalse("旁边的句点", followUp.isTapElsewhere(listOf(line(430f to 395f)), 2f))
        assertFalse("下一个字的第一笔还有别的笔", followUp.isTapElsewhere(listOf(farDot, line(900f to 950f, 1000f to 950f)), 2f))
        assertFalse("远处的一横", followUp.isTapElsewhere(listOf(line(900f to 900f, 1000f to 905f)), 2f))
        followUp.cancel()
        assertFalse(followUp.isTapElsewhere(listOf(farDot), 2f))
    }
}
