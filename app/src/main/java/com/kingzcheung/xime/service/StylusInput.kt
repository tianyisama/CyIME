package com.kingzcheung.xime.service

import android.annotation.SuppressLint
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.res.Configuration
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.view.MotionEvent
import android.view.View
import androidx.annotation.RequiresApi
import androidx.core.content.ContextCompat
import com.kingzcheung.xime.handwriting.HandwritingEngine
import com.kingzcheung.xime.handwriting.StrokePoint
import com.kingzcheung.xime.settings.InputLanguage
import com.kingzcheung.xime.ui.keyboard.HandwritingInputSession
import com.kingzcheung.xime.ui.keyboard.HandwritingPhase
import com.kingzcheung.xime.ui.keyboard.recognizeChinese
import com.kingzcheung.xime.util.FileLogger
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex

/*
 * 用笔（他 12-13：「我 S Pen 拔出来没有自动切换手写，也没有能直接在输入框写字，适配啥了？」）。
 * 目的：用笔的人拔笔就能写，不用手动切换。这里管键盘之外的三件事：
 * 1. [PenAutoHandwriting]：拔出 S Pen / 用笔点输入框 → 进手写板；插回笔 / 用手指点输入框 → 回到原来的键盘。
 * 2. [SamsungPenSlot]：三星笔槽插拔广播（以前只在手写训练页听）。
 * 3. [StylusFieldInk]：系统手写接口（Android 13 起有，14 起系统默认开）：不弹键盘，用笔直接在输入框上写，认出的字直接上屏。
 * 键盘上「手指打字、笔写字」和防手掌在 ui/keyboard/PenKeyboardInk.kt。
 */

/**
 * 三星笔槽插拔广播（非公开，S23 Ultra 等有笔槽的机型发；外接笔的平板如 Tab S8+ 不发）。
 * extra 为 true 表示笔已插回。是粘性广播：注册时会立刻收到上一次的状态（[BroadcastReceiver.isInitialStickyBroadcast]）。
 */
internal object SamsungPenSlot {
    const val ACTION = "com.samsung.pen.INSERT"
    const val EXTRA_INSERTED = "penInsert"

    /** 开始听；返回停止听的函数。没有这个广播的设备上什么都不会收到。 */
    fun listen(context: Context, onChange: (out: Boolean, initial: Boolean) -> Unit): () -> Unit {
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) {
                if (!intent.hasExtra(EXTRA_INSERTED)) return
                val out = !intent.getBooleanExtra(EXTRA_INSERTED, true)
                FileLogger.w("Stylus", "S Pen ${if (out) "out" else "in"} initial=$isInitialStickyBroadcast")
                onChange(out, isInitialStickyBroadcast)
            }
        }
        // 系统发的广播，要 EXPORTED 才收得到（同手写训练页）。
        val registered = runCatching {
            ContextCompat.registerReceiver(context, receiver, IntentFilter(ACTION), ContextCompat.RECEIVER_EXPORTED)
        }.isSuccess
        return { if (registered) runCatching { context.unregisterReceiver(receiver) } }
    }
}

/**
 * 输入框上直接用笔写（系统手写接口）：系统发现笔在输入框上写字，就叫输入法接手（onStartStylusHandwriting），
 * 之后笔的事件都进输入法的「墨迹窗」（getStylusHandwritingWindow，盖满屏幕的透明窗）。这里在墨迹窗上画笔迹，
 * 停顿后用手写板同一个中文识别（[recognizeChinese]，叠写、切字、接续规则都一样）认出来，首选直接上屏，然后结束这次手写，
 * 笔又能点别的地方。不弹键盘。
 *
 * 不接手的情况（返回 false，系统照常把笔当点按）：设置关着、密码框、中文手写模型没装。
 * 能不能触发要看系统：Android 14 起系统设置里「在文本框中书写」（stylus_handwriting_enabled）默认开；
 * 应用自己画的输入框（游戏、部分 WebView）系统不发起，就没有这个功能，用键盘上的笔写字或手写板。
 */
@RequiresApi(33)
internal class StylusFieldInk(
    private val context: Context,
    private val scope: CoroutineScope,
    private val host: Host,
) {
    interface Host {
        val enabled: Boolean
        /** 密码框等不让写。 */
        fun fieldAllowsInk(): Boolean
        val pauseMs: Long
        fun window(): android.view.Window?
        fun commit(text: String)
        fun finish()
    }

    private val mutex = Mutex()
    private var view: StylusInkView? = null
    private val session: HandwritingInputSession = HandwritingInputSession(scope, { host.pauseMs },
        recognize = { strokes -> recognizeChinese(context, strokes, host.pauseMs, mutex) },
        onNewCharacter = {},
        onRecognition = { segments ->
            val text = segments.mapNotNull { it.candidates.firstOrNull()?.char }.joinToString("")
            if (text.isNotEmpty()) {
                host.commit(text)
                // 写的字和手写板点选一样学（无痕时 learnSelection 自己不学）。
                com.kingzcheung.xime.handwriting.HandwritingTemplates.learnSelection(context, text)
            }
            view?.invalidate()
            // 认完这一批、笔没在写：结束这次手写，笔又能点别处（不然系统要等 10 秒没动静才放）。
            if (!hasInk()) host.finish()
        },
        onKey = {})

    private fun hasInk(): Boolean = session.strokes.isNotEmpty() || session.currentStroke.isNotEmpty()

    init {
        // 没认出字（笔画太乱）：清掉笔迹，结束这次手写，不让笔卡在墨迹窗里等系统超时。
        scope.launch {
            androidx.compose.runtime.snapshotFlow { session.phase }.collect {
                if (it == HandwritingPhase.NO_RESULT) {
                    session.clear()
                    view?.invalidate()
                    host.finish()
                }
            }
        }
    }

    /** 系统察觉到笔要写了（悬停在输入框上）：先在后台加载模型。 */
    fun prepare() {
        if (!host.enabled) return
        scope.launch(Dispatchers.IO) { runCatching { HandwritingEngine.warmUp(context, InputLanguage.CHINESE) } }
    }

    fun start(): Boolean {
        if (!host.enabled || !host.fieldAllowsInk()) return false
        if (!HandwritingEngine.hasModel(context, InputLanguage.CHINESE)) {
            FileLogger.w("Stylus", "field ink refused: no Chinese handwriting model")
            return false
        }
        val window = host.window() ?: return false
        val ink = view ?: StylusInkView(window.context, session).also { view = it }
        if (ink.parent == null) window.setContentView(ink)
        session.clear()
        ink.invalidate()
        prepare()
        return true
    }

    /** 这次手写结束（系统超时、我们认完、输入框没了）：没认完的笔迹丢掉，不上屏半个字。 */
    fun finished() {
        session.clear()
        view?.invalidate()
    }
}

/** 墨迹窗里的笔迹：只画、只收笔的事件（系统只把笔的事件送进来）。坐标用窗口坐标，墨迹窗盖满屏。 */
@SuppressLint("ViewConstructor")
internal class StylusInkView(context: Context, private val session: HandwritingInputSession) : View(context) {
    private val night = context.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK ==
        Configuration.UI_MODE_NIGHT_YES
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = if (night) Color.rgb(0x9E, 0xC9, 0xFF) else Color.rgb(0x1A, 0x5C, 0xD6)
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
        strokeWidth = 3.5f * resources.displayMetrics.density
    }
    private val path = Path()
    private var token = -1

    init {
        setBackgroundColor(Color.TRANSPARENT)
    }

    fun onPen(event: MotionEvent) {
        fun points(): List<StrokePoint> = (0 until event.historySize).map {
            StrokePoint(event.getHistoricalX(it), event.getHistoricalY(it), event.getHistoricalEventTime(it), pen = true,
                pressure = event.getHistoricalPressure(it))
        } + StrokePoint(event.x, event.y, event.eventTime, pen = true, pressure = event.pressure)
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> token = session.begin(points().last())
            MotionEvent.ACTION_MOVE -> session.moveAll(token, points())
            MotionEvent.ACTION_UP -> { session.moveAll(token, points()); session.end(token) }
            MotionEvent.ACTION_CANCEL -> session.end(token, cancelled = true)
        }
        invalidate()
    }

    @SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(event: MotionEvent): Boolean {
        onPen(event)
        return true
    }

    override fun onDraw(canvas: Canvas) {
        if (session.phase == HandwritingPhase.IDLE && session.strokes.isEmpty() && session.currentStroke.isEmpty()) return
        for (stroke in session.strokes + listOf(session.currentStroke)) {
            if (stroke.isEmpty()) continue
            path.reset()
            path.moveTo(stroke[0].x, stroke[0].y)
            if (stroke.size == 1) path.lineTo(stroke[0].x + 0.1f, stroke[0].y)
            for (i in 1 until stroke.size) path.lineTo(stroke[i].x, stroke[i].y)
            canvas.drawPath(path, paint)
        }
    }
}
