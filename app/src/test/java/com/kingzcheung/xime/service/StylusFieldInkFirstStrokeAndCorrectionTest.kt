package com.kingzcheung.xime.service

import android.app.Activity
import android.app.Application
import android.view.InputDevice
import android.view.MotionEvent
import android.view.View
import android.view.Window
import android.widget.TextView
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.kingzcheung.xime.handwriting.HandwritingCandidate
import com.kingzcheung.xime.handwriting.OverlappedHandwritingRecognizer.Segment
import com.kingzcheung.xime.handwriting.StrokePoint
import com.kingzcheung.xime.settings.InputLanguage
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.annotation.Config

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(AndroidJUnit4::class)
@Config(sdk = [34], application = Application::class)
class StylusFieldInkFirstStrokeAndCorrectionTest {

    private fun stylusEvent(
        action: Int,
        x: Float,
        y: Float,
        downTime: Long,
        eventTime: Long,
        history: List<Triple<Float, Float, Long>> = emptyList(),
    ): MotionEvent {
        val props = arrayOf(
            MotionEvent.PointerProperties().apply {
                id = 0
                toolType = MotionEvent.TOOL_TYPE_STYLUS
            },
        )
        fun coords(px: Float, py: Float) = arrayOf(
            MotionEvent.PointerCoords().apply {
                this.x = px
                this.y = py
                pressure = 0.6f
                size = 0.1f
            },
        )
        val firstX = history.firstOrNull()?.first ?: x
        val firstY = history.firstOrNull()?.second ?: y
        val firstT = history.firstOrNull()?.third ?: eventTime
        val ev = MotionEvent.obtain(
            downTime, firstT, action, 1, props, coords(firstX, firstY),
            0, 0, 1f, 1f, 0, 0, InputDevice.SOURCE_STYLUS, 0,
        )
        for (i in 1 until history.size) {
            val (hx, hy, ht) = history[i]
            ev.addBatch(ht, coords(hx, hy), 0)
        }
        if (history.isNotEmpty()) {
            ev.addBatch(eventTime, coords(x, y), 0)
        }
        return ev
    }

    private class FakeHost(private val windowRef: Window) : StylusFieldInk.Host {
        override val enabled: Boolean = true
        override fun fieldAllowsInk(): Boolean = true
        override fun activeLanguage(): InputLanguage = InputLanguage.CHINESE
        override val pauseMs: Long = 200L
        override fun window(): Window = windowRef
        val buffer = StringBuilder()
        var finishCalls = 0
        var allowReplace = true

        override fun commit(text: String) {
            buffer.append(text)
        }

        override fun replaceJustCommitted(expectedText: String, replacement: String): Boolean {
            if (!allowReplace || expectedText.isEmpty() || !buffer.endsWith(expectedText)) return false
            buffer.delete(buffer.length - expectedText.length, buffer.length)
            buffer.append(replacement)
            return true
        }

        override fun finish() {
            finishCalls++
        }
    }

    private fun createFieldInk(
        scope: CoroutineScope,
        window: Window,
        recognize: suspend (List<List<StrokePoint>>) -> List<Segment>,
    ): Pair<StylusFieldInk, FakeHost> {
        val host = FakeHost(window)
        val ink = StylusFieldInk(
            context = window.context,
            scope = scope,
            host = host,
            recognizeOverride = recognize,
            hasModelOverride = { true },
        )
        return ink to host
    }

    @Test
    fun `prepare pre-attaches ink view and window callback before start`() = runTest {
        val activity = Robolectric.buildActivity(Activity::class.java).create().get()
        val (fieldInk, _) = createFieldInk(backgroundScope, activity.window) {
            listOf(Segment(0, it.size, listOf(HandwritingCandidate("你", 0.9f))))
        }
        fieldInk.prepare()
        assertNotNull("prepare 必须提前挂载 StylusInkView", fieldInk.inkViewForTest)
        assertNotNull("StylusInkView 必须已有父容器", fieldInk.inkViewForTest!!.parent)
        assertTrue("Window.Callback 必须安装兜底包装器", activity.window.callback is StylusWindowCallback)
        fieldInk.finished()
    }

    @Test
    fun `zero-size unlaid-out first frame still captures 100 percent of first stroke`() = runTest {
        val activity = Robolectric.buildActivity(Activity::class.java).create().get()
        val captured = mutableListOf<List<StrokePoint>>()
        val (fieldInk, host) = createFieldInk(backgroundScope, activity.window) { strokes ->
            captured += strokes
            listOf(Segment(0, strokes.size, listOf(HandwritingCandidate("一", 0.95f))))
        }
        // 不调 prepare、也不触发 layout：此时 StylusInkView 仍为 0x0
        assertTrue(fieldInk.start())
        val inkView = fieldInk.inkViewForTest!!
        assertEquals(0, inkView.width)
        assertEquals(0, inkView.height)

        val cb = activity.window.callback!!
        val down = stylusEvent(MotionEvent.ACTION_DOWN, 120f, 300f, 100L, 100L)
        val move = stylusEvent(
            MotionEvent.ACTION_MOVE, 240f, 300f, 100L, 120L,
            history = listOf(Triple(160f, 300f, 108L), Triple(200f, 300f, 114L)),
        )
        val up = stylusEvent(MotionEvent.ACTION_UP, 260f, 300f, 100L, 130L)
        assertTrue(cb.dispatchTouchEvent(down))
        assertTrue(cb.dispatchTouchEvent(move))
        assertTrue(cb.dispatchTouchEvent(up))
        down.recycle(); move.recycle(); up.recycle()

        assertEquals("0x0 首帧必须完整捕获第一笔", 1, fieldInk.sessionForTest.strokes.size)
        assertTrue("历史采样点必须全部保留", fieldInk.sessionForTest.strokes[0].size >= 4)

        advanceTimeBy(250L); runCurrent()
        assertEquals("一", host.buffer.toString())
        assertEquals(1, captured.size)
        fieldInk.finished()
    }

    @Test
    fun `orphan ACTION_MOVE without ACTION_DOWN recovers full stroke instead of dropping`() = runTest {
        val activity = Robolectric.buildActivity(Activity::class.java).create().get()
        val (fieldInk, host) = createFieldInk(backgroundScope, activity.window) { strokes ->
            listOf(Segment(0, strokes.size, listOf(HandwritingCandidate("人", 0.92f))))
        }
        assertTrue(fieldInk.start())
        val inkView = fieldInk.inkViewForTest!!
        // 模拟 ROM 接管时漏发 ACTION_DOWN，直接发带历史点的 ACTION_MOVE + ACTION_UP
        val move = stylusEvent(
            MotionEvent.ACTION_MOVE, 180f, 220f, 50L, 70L,
            history = listOf(Triple(100f, 200f, 55L), Triple(140f, 210f, 62L)),
        )
        val up = stylusEvent(MotionEvent.ACTION_UP, 210f, 230f, 50L, 85L)
        inkView.onPen(move)
        inkView.onPen(up)
        move.recycle(); up.recycle()

        assertEquals("孤立 ACTION_MOVE 必须合成起笔", 1, fieldInk.sessionForTest.strokes.size)
        assertTrue(fieldInk.sessionForTest.strokes[0].size >= 3)
        advanceTimeBy(250L); runCurrent()
        assertEquals("人", host.buffer.toString())
        fieldInk.finished()
    }

    @Test
    fun `continuous 200 strokes across follow-up and restarts drop zero first strokes`() = runTest {
        val activity = Robolectric.buildActivity(Activity::class.java).create().get()
        var recognizedStrokes = 0
        val (fieldInk, host) = createFieldInk(backgroundScope, activity.window) { strokes ->
            recognizedStrokes += strokes.size
            listOf(Segment(0, strokes.size, listOf(HandwritingCandidate("字", 0.95f))))
        }
        assertTrue(fieldInk.start())
        val cb = activity.window.callback!!
        var t = 1000L
        for (i in 0 until 200) {
            // 每 25 笔模拟一次会话结束再重启、或切换输入框
            if (i > 0 && i % 50 == 0) {
                fieldInk.onStartInput()
                assertTrue(fieldInk.start())
            } else if (i > 0 && i % 25 == 0) {
                advanceTimeBy(3000L); runCurrent() // 等待 followUp 自动结束
                assertTrue(fieldInk.start())
            }
            val x = 100f + (i % 5) * 80f
            val y = 300f
            val d = stylusEvent(MotionEvent.ACTION_DOWN, x, y, t, t)
            val m = stylusEvent(MotionEvent.ACTION_MOVE, x + 40f, y, t, t + 10)
            val u = stylusEvent(MotionEvent.ACTION_UP, x + 50f, y, t, t + 20)
            cb.dispatchTouchEvent(d)
            cb.dispatchTouchEvent(m)
            cb.dispatchTouchEvent(u)
            d.recycle(); m.recycle(); u.recycle()
            advanceTimeBy(250L); runCurrent()
            t += 500L
        }
        assertEquals("连续 200 笔首笔丢笔数必须为 0/200", 200, recognizedStrokes)
        assertEquals(200, host.buffer.length)
        fieldInk.finished()
    }

    @Test
    fun `correction bar shows alternatives replaces safely and auto-dismisses without dropping next stroke`() = runTest {
        val activity = Robolectric.buildActivity(Activity::class.java).create().get()
        var call = 0
        val (fieldInk, host) = createFieldInk(backgroundScope, activity.window) { strokes ->
            call++
            if (call == 1) {
                listOf(
                    Segment(
                        0, strokes.size,
                        listOf(
                            HandwritingCandidate("侧", 0.45f),
                            HandwritingCandidate("测", 0.42f),
                            HandwritingCandidate("厕", 0.10f),
                        ),
                    ),
                )
            } else {
                listOf(Segment(0, strokes.size, listOf(HandwritingCandidate("试", 0.94f))))
            }
        }
        assertTrue(fieldInk.start())
        val inkView = fieldInk.inkViewForTest!!
        val bar = fieldInk.correctionBarForTest!!

        val d1 = stylusEvent(MotionEvent.ACTION_DOWN, 200f, 400f, 10L, 10L)
        val u1 = stylusEvent(MotionEvent.ACTION_UP, 260f, 400f, 10L, 30L)
        inkView.onPen(d1); inkView.onPen(u1); d1.recycle(); u1.recycle()
        advanceTimeBy(250L); runCurrent()

        assertEquals("侧", host.buffer.toString())
        assertTrue("低置信识别后必须弹出轻量悬浮纠错条", bar.isShowing())
        assertEquals(listOf("测", "厕"), bar.activeOffer?.alternatives)

        // 点击备选芯片「测」原地替换刚上屏的「侧」
        var chipToClick: View? = null
        for (idx in 0 until bar.childCount) {
            val child = bar.getChildAt(idx)
            if (child is TextView && child.text == "测") {
                chipToClick = child
                break
            }
        }
        assertNotNull("纠错条中应存在备选芯片「测」", chipToClick)
        chipToClick!!.performClick()
        assertEquals("点选备选后应原地替换为「测」", "测", host.buffer.toString())
        assertEquals("原字应保留回备选首位防误点", "侧", bar.activeOffer?.alternatives?.firstOrNull())

        // 继续落笔写下一个字：纠错条立即消失且绝不丢新字第一笔
        val d2 = stylusEvent(MotionEvent.ACTION_DOWN, 320f, 400f, 500L, 500L)
        val u2 = stylusEvent(MotionEvent.ACTION_UP, 380f, 400f, 500L, 520L)
        inkView.onPen(d2); inkView.onPen(u2); d2.recycle(); u2.recycle()
        assertFalse("开始写下一笔时纠错条必须零延迟隐藏", bar.isShowing())
        assertEquals("新字第一笔必须完整入栈", 1, fieldInk.sessionForTest.strokes.size)

        advanceTimeBy(250L); runCurrent()
        assertEquals("测试", host.buffer.toString())

        // 验证光标移走时拒绝误删
        host.allowReplace = false
        assertFalse(host.replaceJustCommitted("试", "是"))
        assertEquals("测试", host.buffer.toString())
        fieldInk.finished()
        advanceUntilIdle()
    }

    @Test
    fun `correction planner prioritizes weakest multi-segment and preserves whole-char collapse`() {
        val segs = listOf(
            Segment(0, 3, listOf(HandwritingCandidate("你", 0.92f), HandwritingCandidate("称", 0.05f))),
            Segment(
                3, 4,
                listOf(HandwritingCandidate("籽", 0.41f), HandwritingCandidate("好", 0.39f), HandwritingCandidate("妈", 0.12f)),
                wholeCandidates = listOf(HandwritingCandidate("保", 0.25f)),
            ),
        )
        val offer = StylusCorrectionPlanner.buildOffer(segs)
        assertNotNull(offer)
        assertEquals("你籽", offer!!.committed)
        assertTrue(offer.lowConfidence)
        assertEquals("最弱段替换「你好」应排第一备选", "你好", offer.alternatives.first())
        assertTrue("整字备选应保留", "保" in offer.alternatives)

        // 锚点定位：顶部空间不足时自动翻到笔迹下方
        val (_, yBelow) = StylusCorrectionPlanner.computeAnchorPosition(
            inkBounds = floatArrayOf(100f, 40f, 200f, 120f),
            barWidth = 180,
            barHeight = 44,
            containerWidth = 1080,
            containerHeight = 1920,
            marginPx = 12,
            gapPx = 12,
            safeTopPx = 48,
        )
        assertEquals("顶部放不下时应翻到笔迹下方", 132, yBelow)
    }

    @Test
    fun `verified replacement preserves original text when editor rejects selection or commit`() {
        val activity = Robolectric.buildActivity(Activity::class.java).create().get()
        val edit = android.widget.EditText(activity).apply {
            setText("前面侧")
            setSelection(text.length)
        }
        fun realIc() = edit.onCreateInputConnection(android.view.inputmethod.EditorInfo())!!

        // 1. 宿主拒绝选区标记：原文保持不动，返回 false
        val rejectSelection = object : android.view.inputmethod.InputConnectionWrapper(realIc(), false) {
            override fun setSelection(start: Int, end: Int): Boolean = false
        }
        assertFalse(rejectSelection.commitVerifiedCandidate("侧", "测"))
        assertEquals("前面侧", edit.text.toString())
        assertEquals(3, edit.selectionStart)
        assertEquals(3, edit.selectionEnd)

        // 2. 宿主接受选区标记但拒绝 commitText：原文绝不被删空，选区自动退回原光标，返回 false
        val rejectCommit = object : android.view.inputmethod.InputConnectionWrapper(realIc(), false) {
            override fun commitText(text: CharSequence?, newCursorPosition: Int): Boolean = false
        }
        assertFalse(rejectCommit.commitVerifiedCandidate("侧", "测"))
        assertEquals("前面侧", edit.text.toString())
        assertEquals(3, edit.selectionStart)
        assertEquals(3, edit.selectionEnd)

        // 3. 宿主正常接受：原子替换为「测」并返回 true
        assertTrue(realIc().commitVerifiedCandidate("侧", "测"))
        assertEquals("前面测", edit.text.toString())
        assertEquals(3, edit.selectionStart)
    }
}
