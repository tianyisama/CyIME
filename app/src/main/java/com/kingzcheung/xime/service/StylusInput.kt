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
import android.view.InputDevice
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.Window
import android.view.inputmethod.CursorAnchorInfo
import android.widget.FrameLayout
import androidx.annotation.RequiresApi
import androidx.core.content.ContextCompat
import com.kingzcheung.xime.handwriting.HandwritingEngine
import com.kingzcheung.xime.handwriting.HandwritingTemplates
import com.kingzcheung.xime.handwriting.OverlappedHandwritingRecognizer
import com.kingzcheung.xime.handwriting.StrokePoint
import com.kingzcheung.xime.handwriting.sPenWidthFactor
import com.kingzcheung.xime.settings.InputLanguage
import com.kingzcheung.xime.ui.keyboard.HandwritingInputSession
import com.kingzcheung.xime.ui.keyboard.HandwritingPhase
import com.kingzcheung.xime.ui.keyboard.recognizeForLanguage
import com.kingzcheung.xime.util.FileLogger
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.withContext

/*
 * 用笔（他 12-13：「我 S Pen 拔出来没有自动切换手写，也没有能直接在输入框写字，适配啥了？」；
 * 12-17：补齐输入框直写的 S Pen 编辑手势——横划删字、来回涂抹删字、竖线分词/合词、∨ 插入空格、∨+写字插入、⌒ 弧线合词、圈选，
 * 以及 Android 15+ 未聚焦输入框直接落笔写字）。
 * 目的：用笔的人拔笔就能写、写完能直接用笔在字上划改，不用切回键盘。这里管键盘之外的三件事：
 * 1. [PenAutoHandwriting]：拔出 S Pen / 用笔点输入框 → 进手写板；插回笔 / 用手指点输入框 → 回到原来的键盘。
 * 2. [SamsungPenSlot]：三星笔槽插拔广播（以前只在手写训练页听）。
 * 3. [StylusFieldInk]：系统手写接口（Android 13 起有，14 起系统默认开并支持编辑手势，15 起支持未聚焦直写）。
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
 * 输入框上直接用笔写与编辑（系统手写接口）：系统发现笔在输入框上写字，就叫输入法接手（onStartStylusHandwriting /
 * onStartConnectionlessStylusHandwriting），之后笔的事件都进输入法的「墨迹窗」（getStylusHandwritingWindow，盖满屏幕的透明窗）。
 * - 落在已有文字上的 S Pen 编辑手势（横划删、涂抹删、竖线分/合、∨ 插空格、∨+上方写字插入、⌒ 弧线合词、圈选）走 Android 14
 *   HandwritingGesture 直接改字；若宿主报未命中任何文字，单笔形状自动回退走正常识字，绝不吞字。
 * - 空白处正常书写走手写板同一套多语言识别（[recognizeForLanguage]），首选直接上屏，然后结束这次手写，笔又能点别处。
 */
@RequiresApi(33)
internal class StylusFieldInk(
    private val context: Context,
    private val scope: CoroutineScope,
    private val host: Host,
    private val recognizeOverride: (suspend (List<List<StrokePoint>>) -> List<OverlappedHandwritingRecognizer.Segment>)? = null,
    private val hasModelOverride: (() -> Boolean)? = null,
) {
    interface Host {
        val enabled: Boolean
        /** 密码框、号码框、显式禁手写的框等不让写。 */
        fun fieldAllowsInk(): Boolean
        /** Android 15+ 未聚焦直写按 inputType 判断是否允许落笔。 */
        fun inputTypeAllowsInk(inputType: Int): Boolean = true
        /** 当前输入法语言（中文/英文/日语），输入框直写按当前语言识别。 */
        fun activeLanguage(): InputLanguage = InputLanguage.CHINESE
        val pauseMs: Long
        fun window(): android.view.Window?
        /** 向宿主请求一次最新光标与可见文字行屏幕边界（不改动常驻监听状态）。 */
        fun requestEditorLayout() {}
        fun editorSnapshot(): StylusEditorSnapshot = StylusEditorSnapshot()
        suspend fun performGesture(plan: StylusGesturePlan): Boolean = false
        suspend fun performInsertTextGesture(point: ScreenPoint, text: String): Boolean = false
        fun commit(text: String)
        /** 原地替换刚上屏的文字（仅在核对光标前文本与 [expectedText] 完全一致时执行，绝不误删）。 */
        fun replaceJustCommitted(expectedText: String, replacement: String): Boolean = false
        /** 认出的字上屏前的写法：中文开着「繁體輸出」时转成正体（同手写板、语音，#1295），其他时候原样。 */
        fun shown(text: String): String = text
        fun finish()
        fun finishConnectionless(text: CharSequence) { finish() }
        /** 屏幕坐标是否落在当前可见的软键盘/工具栏区域内：若落点在键盘或工具栏上，立即结束输入框直写，绝不当成笔迹。 */
        fun isPointOnKeyboard(rawX: Float, rawY: Float): Boolean = false
    }

    private sealed interface PendingResolution {
        data class DirectGesture(
            val plan: StylusGesturePlan,
            val rawStrokes: List<List<StrokePoint>>,
        ) : PendingResolution

        data class InsertText(
            val plan: StylusGesturePlan.InsertHandwrittenText,
            val segments: List<OverlappedHandwritingRecognizer.Segment>,
        ) : PendingResolution

        /** 等下一个字时用笔点了别处：不认，马上结束手写。 */
        data object TapElsewhere : PendingResolution
    }

    /** 认完一个字后等下一个字（#1202）。 */
    private val followUp = StylusFollowUp(scope)
    /** 正在认、刚认完的那一批笔迹：认完上屏时笔迹已经清掉，靠它知道字写在哪。 */
    private var recognizedInk: List<List<StrokePoint>> = emptyList()

    private val mutex = Mutex()
    private val chineseRecognizer = OverlappedHandwritingRecognizer(
        hanWideRatio = OverlappedHandwritingRecognizer.HAN_WIDE_RATIO,
    )
    private var container: FrameLayout? = null
    private var view: StylusInkView? = null
    private var correctionBar: StylusCorrectionBarView? = null
    private var wrappedWindow: Window? = null
    private var activeStylusSession = false
    private var connectionless = false
    private var pendingResolution: PendingResolution? = null
    var latestAnchorInfo: CursorAnchorInfo? = null
        private set

    internal val inkViewForTest: StylusInkView? get() = view
    internal val correctionBarForTest: StylusCorrectionBarView? get() = correctionBar
    internal val sessionForTest: HandwritingInputSession get() = session

    private val gesturePlaceholderSegment = listOf(
        OverlappedHandwritingRecognizer.Segment(
            startStroke = 0,
            strokeCount = 1,
            candidates = emptyList(),
        ),
    )

    private fun currentDensity(): Float =
        (view?.resources?.displayMetrics?.density ?: context.resources.displayMetrics.density).coerceAtLeast(0.5f)

    private fun effectivePauseMs(): Long {
        val base = host.pauseMs
        if (connectionless) return base
        return if (StylusHandwritingGestures.needsCaretFollowUpWait(session.strokes, currentDensity())) {
            maxOf(base, StylusHandwritingGestures.CARET_FOLLOW_UP_PAUSE_MS)
        } else {
            base
        }
    }

    private val session: HandwritingInputSession = HandwritingInputSession(
        scope = scope,
        pauseMillis = ::effectivePauseMs,
        recognize = recognizing@{ strokes ->
            val (screenOffset, editorSnap, isConnless) = withContext(Dispatchers.Main.immediate) {
                Triple(
                    view?.screenOffset() ?: ScreenPoint(0f, 0f),
                    if (connectionless) StylusEditorSnapshot() else host.editorSnapshot(),
                    connectionless,
                )
            }
            recognizedInk = strokes
            if (!isConnless && followUp.isTapElsewhere(strokes, currentDensity())) {
                pendingResolution = PendingResolution.TapElsewhere
                return@recognizing gesturePlaceholderSegment
            }
            val plan = if (isConnless) null else {
                val screenStrokes = StylusHandwritingGestures.offsetStrokesToScreen(strokes, screenOffset.x, screenOffset.y)
                StylusHandwritingGestures.classify(screenStrokes, currentDensity(), editorSnap)
            }
            when (plan) {
                is StylusGesturePlan.InsertHandwrittenText -> {
                    val contentStrokes = strokes.drop(1)
                    val contentSegments = recognizeOverride?.invoke(contentStrokes) ?: recognizeForLanguage(
                        context, host.activeLanguage(), contentStrokes, host.pauseMs, mutex,
                        chineseRecognizer = chineseRecognizer,
                    )
                    pendingResolution = PendingResolution.InsertText(plan, contentSegments)
                    contentSegments.ifEmpty { gesturePlaceholderSegment }
                }
                null -> {
                    pendingResolution = null
                    recognizeOverride?.invoke(strokes)
                        ?: recognizeForLanguage(
                            context, host.activeLanguage(), strokes, host.pauseMs, mutex,
                            chineseRecognizer = chineseRecognizer,
                        )
                }
                else -> {
                    pendingResolution = PendingResolution.DirectGesture(plan, strokes)
                    gesturePlaceholderSegment
                }
            }
        },
        onNewCharacter = {},
        onRecognition = { segments ->
            val resolution = pendingResolution
            pendingResolution = null
            when (resolution) {
                null -> commitRecognizedSegments(segments)
                is PendingResolution.DirectGesture -> handleDirectGesture(resolution)
                is PendingResolution.InsertText -> handleInsertTextGesture(resolution)
                PendingResolution.TapElsewhere -> {
                    view?.invalidate()
                    if (!hasInk()) finishActiveSession()
                }
            }
        },
        onKey = {},
    )

    private fun hasInk(): Boolean = session.strokes.isNotEmpty() || session.currentStroke.isNotEmpty()

    private fun dismissCorrectionBar() {
        correctionBar?.dismiss()
    }

    private fun inkBoundsOf(strokes: List<List<StrokePoint>>): FloatArray? {
        var x0 = Float.POSITIVE_INFINITY
        var y0 = Float.POSITIVE_INFINITY
        var x1 = Float.NEGATIVE_INFINITY
        var y1 = Float.NEGATIVE_INFINITY
        var any = false
        for (st in strokes) {
            for (pt in st) {
                any = true
                if (pt.x < x0) x0 = pt.x
                if (pt.y < y0) y0 = pt.y
                if (pt.x > x1) x1 = pt.x
                if (pt.y > y1) y1 = pt.y
            }
        }
        return if (any) floatArrayOf(x0, y0, x1, y1) else null
    }

    private fun showCorrectionOffer(offer: StylusCorrectionPlanner.Offer, anchorInk: List<List<StrokePoint>>) {
        val bar = correctionBar ?: return
        val hostView = container ?: view ?: return
        val cw = hostView.width.takeIf { it > 0 } ?: context.resources.displayMetrics.widthPixels
        val ch = hostView.height.takeIf { it > 0 } ?: context.resources.displayMetrics.heightPixels
        val bounds = inkBoundsOf(anchorInk)
        bar.show(
            offer = offer,
            inkBounds = bounds,
            containerWidth = cw,
            containerHeight = ch,
            onPick = { alt ->
                val cur = bar.activeOffer ?: return@show
                val replaced = host.replaceJustCommitted(cur.committed, alt)
                if (replaced) {
                    HandwritingTemplates.learnSelection(context, alt)
                    val next = StylusCorrectionPlanner.afterPick(cur, alt)
                    if (next.alternatives.isNotEmpty()) {
                        showCorrectionOffer(next, anchorInk)
                        followUp.wait(anchorInk, ::hasInk, FOLLOW_UP_AFTER_PICK_MS) {
                            dismissCorrectionBar()
                            finishActiveSession()
                        }
                    } else {
                        dismissCorrectionBar()
                    }
                } else {
                    dismissCorrectionBar()
                }
            },
            onDismiss = {
                dismissCorrectionBar()
                if (!hasInk()) finishActiveSession()
            },
        )
    }

    /** 每段的首选连起来，按 [Host.shown] 的写法。 */
    private fun firstText(segments: List<OverlappedHandwritingRecognizer.Segment>): String =
        segments.mapNotNull { it.candidates.firstOrNull()?.char }.joinToString("").let { if (it.isEmpty()) it else host.shown(it) }

    private fun commitRecognizedSegments(segments: List<OverlappedHandwritingRecognizer.Segment>) {
        val text = firstText(segments)
        if (connectionless) {
            if (text.isNotEmpty()) HandwritingTemplates.learnSelection(context, text)
            dismissCorrectionBar()
            view?.invalidate()
            if (!hasInk()) finishActiveSession(text)
            return
        }
        if (text.isNotEmpty()) {
            host.commit(text)
            // 写的字和手写板点选一样学（无痕时 learnSelection 自己不学）。
            HandwritingTemplates.learnSelection(context, text)
        }
        view?.invalidate()
        // 认完这一批、笔没在写：若有备选候选则弹出轻量悬浮纠错条，并适当延后收起以便点选修正；
        // 继续落笔写下一个字时纠错条零延迟收起，不吞首笔。
        if (text.isEmpty()) {
            dismissCorrectionBar()
            if (!hasInk()) finishActiveSession()
        } else {
            val offer = StylusCorrectionPlanner.buildOffer(segments)?.let { raw ->
                val shownCommitted = host.shown(raw.committed)
                val shownAlts = raw.alternatives.map { host.shown(it) }.filter { it.isNotEmpty() && it != shownCommitted }.distinct()
                if (shownAlts.isEmpty()) null else raw.copy(committed = shownCommitted, alternatives = shownAlts)
            }
            if (offer != null && !hasInk()) {
                showCorrectionOffer(offer, recognizedInk)
                val waitMs = if (offer.lowConfidence) FOLLOW_UP_LOW_CONF_MS else FOLLOW_UP_HIGH_CONF_MS
                followUp.wait(recognizedInk, ::hasInk, waitMs) {
                    dismissCorrectionBar()
                    finishActiveSession()
                }
            } else {
                dismissCorrectionBar()
                followUp.wait(recognizedInk, ::hasInk) {
                    dismissCorrectionBar()
                    finishActiveSession()
                }
            }
        }
    }

    private fun handleDirectGesture(resolution: PendingResolution.DirectGesture) {
        scope.launch {
            val applied = host.performGesture(resolution.plan)
            if (applied) {
                FileLogger.i("Stylus") { "gesture applied: ${resolution.plan::class.simpleName}" }
                dismissCorrectionBar()
                view?.invalidate()
                if (!hasInk()) finishActiveSession()
                return@launch
            }
            // 多折返涂抹不是任何文字，未命中时直接收起墨迹，不送识别器出乱字。
            if ((resolution.plan as? StylusGesturePlan.Delete)?.isScribble == true) {
                view?.invalidate()
                if (!hasInk()) finishActiveSession()
                return@launch
            }
            // 单笔横线/竖线/∨/⌒/○ 宿主未命中任何已有文字时，自动回退按普通手写认字上屏。
            val fallbackSegments = withContext(Dispatchers.Default) {
                recognizeOverride?.invoke(resolution.rawStrokes)
                    ?: recognizeForLanguage(
                        context, host.activeLanguage(), resolution.rawStrokes, host.pauseMs, mutex,
                        chineseRecognizer = chineseRecognizer,
                    )
            }
            if (!hasInk()) {
                commitRecognizedSegments(fallbackSegments)
            } else {
                val text = firstText(fallbackSegments)
                if (text.isNotEmpty() && !connectionless) {
                    host.commit(text)
                    HandwritingTemplates.learnSelection(context, text)
                }
                view?.invalidate()
            }
        }
    }

    private fun handleInsertTextGesture(resolution: PendingResolution.InsertText) {
        val text = firstText(resolution.segments)
        if (text.isEmpty()) {
            view?.invalidate()
            if (!hasInk()) finishActiveSession()
            return
        }
        scope.launch {
            val inserted = host.performInsertTextGesture(resolution.plan.point, text)
            if (!inserted) host.commit(text)
            HandwritingTemplates.learnSelection(context, text)
            view?.invalidate()
            if (!hasInk()) finishActiveSession()
        }
    }

    private fun finishActiveSession(connectionlessText: CharSequence = "") {
        followUp.cancel()
        dismissCorrectionBar()
        activeStylusSession = false
        val wasConnectionless = connectionless
        connectionless = false
        if (wasConnectionless) host.finishConnectionless(connectionlessText) else host.finish()
    }

    init {
        // 没认出字（笔画太乱）：清掉笔迹，结束这次手写，不让笔卡在墨迹窗里等系统超时。
        scope.launch {
            androidx.compose.runtime.snapshotFlow { session.phase }.collect {
                if (it == HandwritingPhase.NO_RESULT) {
                    pendingResolution = null
                    session.clear()
                    view?.invalidate()
                    finishActiveSession("")
                }
            }
        }
    }

    fun onStartInput() {
        latestAnchorInfo = null
        followUp.cancel()
        dismissCorrectionBar()
        activeStylusSession = false
        pendingResolution = null
        chineseRecognizer.reset()
        view?.resetStrokeState()
        session.clear()
        view?.invalidate()
    }

    fun onCursorAnchorInfo(info: CursorAnchorInfo) {
        latestAnchorInfo = info
    }

    private fun hasModelForLanguage(lang: InputLanguage): Boolean =
        hasModelOverride?.invoke() ?: (HandwritingEngine.hasModel(context, lang) ||
            (lang == InputLanguage.ENGLISH && com.kingzcheung.xime.handwriting.EnglishWordRecognizer.isAvailable(context)) ||
            (lang == InputLanguage.JAPANESE && com.kingzcheung.xime.handwriting.CyInkJaRecognizer.isAvailable(context)))

    /**
     * 预挂墨迹窗与窗口级事件兜底：
     * - 在 [prepare]（系统探测到悬停/即将起笔）阶段即挂载 [StylusInkView] 完成首帧测量布局；
     * - 安装 [StylusWindowCallback] 兜底，即便首帧 [StylusInkView] 尚未完成 layout（宽/高为 0）或被容器跳过命中测试，
     *   仍将手写笔首笔事件直达 [StylusInkView.onPenFromWindow]，消除首笔消失。
     */
    private fun ensureInkWindowAttached(): StylusInkView? {
        val window = host.window() ?: return null
        val root = container ?: FrameLayout(window.context).apply {
            setBackgroundColor(Color.TRANSPARENT)
        }.also { container = it }
        val ink = view ?: StylusInkView(window.context, session).also {
            it.onStrokeBegan = { dismissCorrectionBar() }
            view = it
            root.addView(
                it,
                FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.MATCH_PARENT,
                ),
            )
        }
        if (correctionBar == null) {
            val bar = StylusCorrectionBarView(window.context)
            correctionBar = bar
            root.addView(
                bar,
                FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                ),
            )
        }
        if (root.parent == null) {
            window.setContentView(root)
        }
        installWindowCallback(window)
        return ink
    }

    private fun installWindowCallback(window: Window) {
        if (wrappedWindow === window) return
        val existing = window.callback ?: return
        if (existing is StylusWindowCallback) {
            wrappedWindow = window
            return
        }
        window.callback = StylusWindowCallback(
            wrapped = existing,
            isActive = { activeStylusSession },
            currentInk = { view },
            shouldSkipFallback = { ev -> correctionBar?.containsWindowEvent(ev) == true },
            onTouchOutsideEditor = { ev ->
                if (ev.actionMasked == MotionEvent.ACTION_DOWN &&
                    view?.isInStroke() != true &&
                    host.isPointOnKeyboard(ev.rawX, ev.rawY)
                ) {
                    finishActiveSession()
                    true
                } else {
                    false
                }
            },
        )
        wrappedWindow = window
    }

    /** 系统察觉到笔要写了（悬停或即将落笔）：预挂墨迹窗、预取排版并后台加载模型。 */
    fun prepare() {
        if (!host.enabled) return
        ensureInkWindowAttached()
        host.requestEditorLayout()
        scope.launch(Dispatchers.IO) {
            val lang = host.activeLanguage()
            runCatching { HandwritingEngine.warmUp(context, lang) }
            if (lang == InputLanguage.JAPANESE && com.kingzcheung.xime.handwriting.CyInkJaRecognizer.isAvailable(context)) {
                runCatching { com.kingzcheung.xime.handwriting.CyInkJaRecognizer.ensureLoaded(context) }
            }
            if (com.kingzcheung.xime.handwriting.FormulaRecognizer.isAvailable(context)) {
                runCatching { com.kingzcheung.xime.handwriting.FormulaRecognizer.ensureLoaded(context) }
            }
        }
    }

    fun start(): Boolean {
        if (!host.enabled || !host.fieldAllowsInk()) return false
        return attachInkWindow(isConnectionless = false, initialAnchor = null)
    }

    fun startConnectionless(inputType: Int, cursorAnchorInfo: CursorAnchorInfo?): Boolean {
        if (!host.enabled || !host.inputTypeAllowsInk(inputType)) return false
        return attachInkWindow(isConnectionless = true, initialAnchor = cursorAnchorInfo)
    }

    private fun attachInkWindow(isConnectionless: Boolean, initialAnchor: CursorAnchorInfo?): Boolean {
        val lang = host.activeLanguage()
        if (!hasModelForLanguage(lang)) {
            FileLogger.w("Stylus", "field ink refused: no handwriting model for $lang")
            return false
        }
        val ink = ensureInkWindowAttached() ?: return false
        followUp.cancel()
        dismissCorrectionBar()
        activeStylusSession = true
        connectionless = isConnectionless
        pendingResolution = null
        if (initialAnchor != null) latestAnchorInfo = initialAnchor
        if (!isConnectionless) host.requestEditorLayout()
        ink.resetStrokeState()
        session.clear()
        ink.invalidate()
        FileLogger.i("Stylus") {
            "attachInkWindow connless=$isConnectionless inkSize=${ink.width}x${ink.height} lang=$lang"
        }
        prepare()
        return true
    }

    /** 这次手写结束（系统超时、我们认完、输入框没了）：没认完的笔迹丢掉，不上屏半个字。 */
    fun finished() {
        followUp.cancel()
        dismissCorrectionBar()
        activeStylusSession = false
        connectionless = false
        pendingResolution = null
        chineseRecognizer.reset()
        view?.resetStrokeState()
        session.clear()
        view?.invalidate()
    }

    companion object {
        private const val FOLLOW_UP_LOW_CONF_MS = 2800L
        private const val FOLLOW_UP_HIGH_CONF_MS = 1800L
        private const val FOLLOW_UP_AFTER_PICK_MS = 1800L
    }
}

/**
 * 手写墨迹窗的 [Window.Callback] 包装器：
 * 解决首次进入输入框时 `StylusInkView` 尚未完成首帧 layout（`0×0`）导致 `DecorView` 命中测试失败、
 * 第一笔完整丢失且无墨迹的问题。正常布局完成后优先走标准视图树分发；若未触达墨迹视图且未被浮条消费，
 * 则兜底直达 [StylusInkView.onPenFromWindow]，且同一事件绝不重复入栈。
 */
internal class StylusWindowCallback(
    private val wrapped: Window.Callback,
    private val isActive: () -> Boolean,
    private val currentInk: () -> StylusInkView?,
    private val shouldSkipFallback: (MotionEvent) -> Boolean,
    private val onTouchOutsideEditor: (MotionEvent) -> Boolean = { false },
) : Window.Callback by wrapped {

    override fun dispatchTouchEvent(event: MotionEvent?): Boolean {
        if (event == null || !isActive()) {
            return wrapped.dispatchTouchEvent(event)
        }
        val ink = currentInk() ?: return wrapped.dispatchTouchEvent(event)
        val isStylus = isStylusMotionEvent(event) ||
            (ink.isInStroke() && event.actionMasked == MotionEvent.ACTION_CANCEL)
        if (!isStylus) {
            return wrapped.dispatchTouchEvent(event)
        }
        if (onTouchOutsideEditor(event)) {
            return false
        }
        ink.clearDispatchMarker()
        if (ink.width > 0 && ink.height > 0) {
            val handled = wrapped.dispatchTouchEvent(event)
            if (ink.wasDispatched() || shouldSkipFallback(event)) {
                return handled
            }
        } else if (shouldSkipFallback(event)) {
            return wrapped.dispatchTouchEvent(event)
        }
        ink.onPenFromWindow(event)
        return true
    }

    companion object {
        internal fun isStylusMotionEvent(event: MotionEvent): Boolean {
            if (event.pointerCount <= 0) return false
            val tool = event.getToolType(0)
            return tool == MotionEvent.TOOL_TYPE_STYLUS ||
                tool == MotionEvent.TOOL_TYPE_ERASER ||
                (event.source and InputDevice.SOURCE_STYLUS) == InputDevice.SOURCE_STYLUS
        }
    }
}

/** 墨迹窗里的笔迹：只画、只收笔的事件（系统只把笔的事件送进来），沿用手写板 S Pen 压感贝塞尔与护底描边。 */
@SuppressLint("ViewConstructor")
internal class StylusInkView(context: Context, private val session: HandwritingInputSession) : View(context) {
    private val night = context.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK ==
        Configuration.UI_MODE_NIGHT_YES
    private val density = resources.displayMetrics.density
    private val baseStrokeWidthPx = 3.4f * density
    private val haloExtraPx = 1.1f * density
    private val eraserRadiusPx = 20f * density

    private val inkColor = if (night) Color.rgb(0x58, 0xB4, 0xFF) else Color.rgb(0x1A, 0x73, 0xE8)
    private val haloColor = if (night) Color.argb(0x73, 0x00, 0x00, 0x00) else Color.argb(0x73, 0xFF, 0xFF, 0xFF)

    private val strokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
    }
    private val dotPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
    }
    private val eraserFillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = if (night) Color.argb(0x28, 0x58, 0xB4, 0xFF) else Color.argb(0x22, 0x1A, 0x73, 0xE8)
    }
    private val eraserRingPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 1.4f * density
        color = if (night) Color.argb(0xB0, 0x58, 0xB4, 0xFF) else Color.argb(0x99, 0x1A, 0x73, 0xE8)
    }

    private val locationBuf = IntArray(2)
    private val windowLocationBuf = IntArray(2)
    private val curveBuf = ArrayList<Float>(256)
    private var token = -1
    private var inStroke = false
    private var erasing = false
    private var lastErase: StrokePoint? = null
    private var eraserCursor: ScreenPoint? = null
    private var dispatchedInCurrentPass = false
    var onStrokeBegan: (() -> Unit)? = null

    init {
        setBackgroundColor(Color.TRANSPARENT)
    }

    internal fun clearDispatchMarker() {
        dispatchedInCurrentPass = false
    }

    internal fun wasDispatched(): Boolean = dispatchedInCurrentPass

    internal fun isInStroke(): Boolean = inStroke

    internal fun resetStrokeState() {
        token = -1
        inStroke = false
        erasing = false
        lastErase = null
        eraserCursor = null
    }

    internal fun onPenFromWindow(event: MotionEvent) {
        if (event.actionMasked == MotionEvent.ACTION_DOWN || (!inStroke && event.actionMasked == MotionEvent.ACTION_MOVE)) {
            FileLogger.i("Stylus") {
                "window fallback captured action=${event.actionMasked} inkSize=${width}x${height} hist=${event.historySize}"
            }
        }
        if (width > 0 && height > 0) {
            getLocationInWindow(windowLocationBuf)
            val ox = windowLocationBuf[0].toFloat()
            val oy = windowLocationBuf[1].toFloat()
            if (ox != 0f || oy != 0f) {
                val copy = MotionEvent.obtain(event)
                try {
                    copy.offsetLocation(-ox, -oy)
                    onPen(copy)
                } finally {
                    copy.recycle()
                }
                return
            }
        }
        onPen(event)
    }

    fun screenOffset(): ScreenPoint {
        getLocationOnScreen(locationBuf)
        return ScreenPoint(locationBuf[0].toFloat(), locationBuf[1].toFloat())
    }

    private fun isPenErasing(event: MotionEvent): Boolean {
        val tool = if (event.pointerCount > 0) event.getToolType(0) else MotionEvent.TOOL_TYPE_UNKNOWN
        return tool == MotionEvent.TOOL_TYPE_ERASER ||
            (tool == MotionEvent.TOOL_TYPE_STYLUS &&
                (event.buttonState and (MotionEvent.BUTTON_STYLUS_PRIMARY or MotionEvent.BUTTON_SECONDARY)) != 0)
    }

    private fun startStroke(pts: List<StrokePoint>) {
        val first = pts.firstOrNull() ?: return
        onStrokeBegan?.invoke()
        token = session.begin(first)
        if (pts.size > 1) session.moveAll(token, pts.drop(1))
        inStroke = true
    }

    fun onPen(event: MotionEvent) {
        dispatchedInCurrentPass = true
        fun points(): List<StrokePoint> = (0 until event.historySize).map {
            StrokePoint(event.getHistoricalX(it), event.getHistoricalY(it), event.getHistoricalEventTime(it), pen = true,
                pressure = event.getHistoricalPressure(it))
        } + StrokePoint(event.x, event.y, event.eventTime, pen = true, pressure = event.pressure)
        val pts = points()
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                erasing = isPenErasing(event)
                lastErase = null
                if (erasing) {
                    inStroke = false
                    session.erase(pts, eraserRadiusPx, null)
                    lastErase = pts.lastOrNull()
                    eraserCursor = lastErase?.let { ScreenPoint(it.x, it.y) }
                } else {
                    eraserCursor = null
                    startStroke(pts)
                }
            }
            MotionEvent.ACTION_MOVE -> {
                if (!erasing && isPenErasing(event)) {
                    if (inStroke) session.end(token, cancelled = true)
                    inStroke = false
                    erasing = true
                    lastErase = null
                }
                if (erasing) {
                    session.erase(pts, eraserRadiusPx, lastErase)
                    lastErase = pts.lastOrNull()
                    eraserCursor = lastErase?.let { ScreenPoint(it.x, it.y) }
                } else if (!inStroke) {
                    // 系统/厂商 ROM 在笔已移动后才接管手写窗时，可能只回放 ACTION_MOVE 而不补 ACTION_DOWN：
                    // 自动以此帧首点起笔并保留全部历史采样，绝不丢弃首笔。
                    FileLogger.i("Stylus") { "recovered orphan ACTION_MOVE as stroke start pts=${pts.size}" }
                    eraserCursor = null
                    startStroke(pts)
                } else {
                    session.moveAll(token, pts)
                }
            }
            MotionEvent.ACTION_UP -> {
                if (erasing) {
                    session.erase(pts, eraserRadiusPx, lastErase)
                } else if (!inStroke) {
                    if (pts.isNotEmpty()) {
                        startStroke(pts)
                        session.end(token)
                    }
                } else {
                    session.moveAll(token, pts)
                    session.end(token)
                }
                inStroke = false
                token = -1
                erasing = false
                lastErase = null
                eraserCursor = null
            }
            MotionEvent.ACTION_CANCEL -> {
                if (!erasing && inStroke) session.end(token, cancelled = true)
                inStroke = false
                token = -1
                erasing = false
                lastErase = null
                eraserCursor = null
            }
        }
        invalidate()
    }

    override fun onHoverEvent(event: MotionEvent): Boolean {
        val showRing = session.hasInk && isPenErasing(event) &&
            event.actionMasked != MotionEvent.ACTION_HOVER_EXIT
        val next = if (showRing) ScreenPoint(event.x, event.y) else null
        if (next != eraserCursor) {
            eraserCursor = next
            invalidate()
        }
        return super.onHoverEvent(event)
    }

    @SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(event: MotionEvent): Boolean {
        onPen(event)
        return true
    }

    override fun onDraw(canvas: Canvas) {
        val ring = eraserCursor
        val idleEmpty = session.phase == HandwritingPhase.IDLE &&
            session.strokes.isEmpty() && session.currentStroke.isEmpty()
        if (idleEmpty && ring == null) return
        for (stroke in session.strokes) drawPressureBezierStroke(canvas, stroke)
        drawPressureBezierStroke(canvas, session.currentStroke)
        if (ring != null) {
            canvas.drawCircle(ring.x, ring.y, eraserRadiusPx, eraserFillPaint)
            canvas.drawCircle(ring.x, ring.y, eraserRadiusPx, eraserRingPaint)
        }
    }

    private fun drawPressureBezierStroke(canvas: Canvas, points: List<StrokePoint>) {
        if (points.isEmpty()) return
        if (points.size == 1) {
            val r = baseStrokeWidthPx * sPenWidthFactor(points[0].pressure) * 0.5f
            dotPaint.color = haloColor
            canvas.drawCircle(points[0].x, points[0].y, r + 0.6f * density, dotPaint)
            dotPaint.color = inkColor
            canvas.drawCircle(points[0].x, points[0].y, r, dotPaint)
            return
        }
        val smoothP = FloatArray(points.size)
        smoothP[0] = points[0].pressure.coerceIn(0f, 1f)
        for (i in 1 until points.size) {
            smoothP[i] = smoothP[i - 1] * 0.6f + points[i].pressure.coerceIn(0f, 1f) * 0.4f
        }
        curveBuf.clear()
        fun push(x: Float, y: Float, w: Float) {
            curveBuf.add(x)
            curveBuf.add(y)
            curveBuf.add(w)
        }
        push(points[0].x, points[0].y, baseStrokeWidthPx * sPenWidthFactor(smoothP[0]))
        if (points.size == 2) {
            push(points[1].x, points[1].y, baseStrokeWidthPx * sPenWidthFactor(smoothP[1]))
        } else {
            var sx = points[0].x
            var sy = points[0].y
            var sw = baseStrokeWidthPx * sPenWidthFactor(smoothP[0])
            for (i in 1 until points.lastIndex) {
                val cx = points[i].x
                val cy = points[i].y
                val ex = (cx + points[i + 1].x) * 0.5f
                val ey = (cy + points[i + 1].y) * 0.5f
                val ew = baseStrokeWidthPx * sPenWidthFactor((smoothP[i] + smoothP[i + 1]) * 0.5f)
                for (step in 1..3) {
                    val t = step / 3f
                    val inv = 1f - t
                    val px = inv * inv * sx + 2f * inv * t * cx + t * t * ex
                    val py = inv * inv * sy + 2f * inv * t * cy + t * t * ey
                    val pw = sw + (ew - sw) * t
                    push(px, py, pw)
                }
                sx = ex
                sy = ey
                sw = ew
            }
            val last = points.last()
            push(last.x, last.y, baseStrokeWidthPx * sPenWidthFactor(smoothP.last()))
        }
        val count = curveBuf.size / 3
        for (pass in 0..1) {
            strokePaint.color = if (pass == 0) haloColor else inkColor
            for (i in 1 until count) {
                val aIdx = (i - 1) * 3
                val bIdx = i * 3
                val w = (curveBuf[aIdx + 2] + curveBuf[bIdx + 2]) * 0.5f
                strokePaint.strokeWidth = if (pass == 0) w + haloExtraPx else w
                canvas.drawLine(curveBuf[aIdx], curveBuf[aIdx + 1], curveBuf[bIdx], curveBuf[bIdx + 1], strokePaint)
            }
        }
    }
}
