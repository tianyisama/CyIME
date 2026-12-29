package com.kingzcheung.xime.service

import android.content.Context
import android.content.res.Configuration
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.util.TypedValue
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import com.kingzcheung.xime.handwriting.OverlappedHandwritingRecognizer

/**
 * S Pen 输入框直写后的轻量纠错候选项规划器（纯逻辑，不依赖 Android View）。
 * 目标：首选直接上屏后，若存在备选候选（尤其是低置信度或多字切分段），提供一键替换刚上屏文字的选项，
 * 不阻塞继续落笔，且多字误切时可通过整字备选一键合回单字。
 */
internal object StylusCorrectionPlanner {
    const val LOW_CONFIDENCE_THRESHOLD = 0.72f
    const val MAX_ALTERNATIVES = 5

    data class Offer(
        val committed: String,
        val alternatives: List<String>,
        val lowConfidence: Boolean,
    )

    fun buildOffer(segments: List<OverlappedHandwritingRecognizer.Segment>): Offer? {
        if (segments.isEmpty()) return null
        val committedParts = segments.mapNotNull { it.candidates.firstOrNull()?.char }
        if (committedParts.size != segments.size) return null
        val committed = committedParts.joinToString("")
        if (committed.isEmpty()) return null

        val topScores = segments.map { it.candidates.firstOrNull()?.score ?: 1f }
        val minScore = topScores.minOrNull() ?: 1f
        val lowConfidence = minScore < LOW_CONFIDENCE_THRESHOLD || segments.size >= 2

        val alts = LinkedHashSet<String>()
        if (segments.size == 1) {
            for (c in segments[0].candidates.drop(1)) {
                if (c.char.isNotEmpty() && c.char != committed) alts.add(c.char)
                if (alts.size >= MAX_ALTERNATIVES) break
            }
        } else {
            // 按置信度从低到高排列各段：优先替换最不确定的那一段
            val segOrder = segments.indices.sortedBy { topScores[it] }
            val weakest = segOrder.firstOrNull() ?: return null
            for (cand in segments[weakest].candidates.drop(1).take(3)) {
                if (cand.char.isEmpty()) continue
                val replaced = buildString {
                    for (i in committedParts.indices) {
                        append(if (i == weakest) cand.char else committedParts[i])
                    }
                }
                if (replaced != committed) alts.add(replaced)
                if (alts.size >= MAX_ALTERNATIVES) break
            }
            // 其余段各补 1 个高顺位备选
            for (idx in segOrder.drop(1)) {
                if (alts.size >= MAX_ALTERNATIVES) break
                val altChar = segments[idx].candidates.getOrNull(1)?.char ?: continue
                if (altChar.isEmpty()) continue
                val replaced = buildString {
                    for (i in committedParts.indices) {
                        append(if (i == idx) altChar else committedParts[i])
                    }
                }
                if (replaced != committed) alts.add(replaced)
            }
            // 多字误切时保留整字备选（一键合回单字）
            val wholeCands = segments.lastOrNull()?.wholeCandidates.orEmpty()
            for (wc in wholeCands.take(2)) {
                if (alts.size >= MAX_ALTERNATIVES) break
                if (wc.char.isNotEmpty() && wc.char != committed) alts.add(wc.char)
            }
        }
        if (alts.isEmpty()) return null
        return Offer(committed = committed, alternatives = alts.toList(), lowConfidence = lowConfidence)
    }

    /** 点选备选替换上屏后，保留原字放回备选首位以防误点。 */
    fun afterPick(previous: Offer, picked: String): Offer {
        val nextAlts = LinkedHashSet<String>()
        if (previous.committed.isNotEmpty() && previous.committed != picked) {
            nextAlts.add(previous.committed)
        }
        for (alt in previous.alternatives) {
            if (alt != picked) nextAlts.add(alt)
            if (nextAlts.size >= MAX_ALTERNATIVES) break
        }
        return Offer(committed = picked, alternatives = nextAlts.toList(), lowConfidence = false)
    }

    private fun clampInt(v: Int, lo: Int, hi: Int): Int =
        if (hi <= lo) lo else if (v < lo) lo else if (v > hi) hi else v

    /** 计算浮条左上角坐标（优先锚在笔迹上方避免手掌遮挡，顶部不够空间时翻到笔迹下方）。 */
    fun computeAnchorPosition(
        inkBounds: FloatArray?,
        barWidth: Int,
        barHeight: Int,
        containerWidth: Int,
        containerHeight: Int,
        marginPx: Int,
        gapPx: Int,
        safeTopPx: Int,
    ): Pair<Int, Int> {
        val safeW = containerWidth.coerceAtLeast(barWidth + marginPx * 2)
        val safeH = containerHeight.coerceAtLeast(barHeight + marginPx * 2)
        val maxX = safeW - barWidth - marginPx
        val maxY = safeH - barHeight - marginPx
        if (inkBounds == null || inkBounds.size < 4) {
            val x = clampInt((safeW - barWidth) / 2, marginPx, maxX)
            val y = clampInt(safeTopPx, marginPx, maxY)
            return x to y
        }
        val cx = (inkBounds[0] + inkBounds[2]) * 0.5f
        val x = clampInt((cx - barWidth * 0.5f).toInt(), marginPx, maxX)
        val aboveY = inkBounds[1].toInt() - gapPx - barHeight
        val y = if (aboveY >= safeTopPx) {
            aboveY
        } else {
            clampInt(inkBounds[3].toInt() + gapPx, marginPx, maxY)
        }
        return x to y
    }
}

/**
 * S Pen 直写墨迹窗内的轻量原生悬浮候选纠错条（零 Compose 窗口开销，<1ms 显示/隐藏）。
 * - 锚在刚写笔迹上方，显示当前上屏词 + 最多 5 个备选候选 + 关闭按钮；
 * - 点任一备选原地替换刚上屏文字，点别处或继续落笔写下一个字时零延迟自动隐藏。
 */
internal class StylusCorrectionBarView(context: Context) : LinearLayout(context) {
    private val density = resources.displayMetrics.density
    private val night = (context.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) ==
        Configuration.UI_MODE_NIGHT_YES

    private val bgColor = if (night) Color.argb(0xF2, 0x22, 0x26, 0x2E) else Color.argb(0xF5, 0xFF, 0xFF, 0xFF)
    private val borderColor = if (night) Color.argb(0x55, 0x8A, 0xB4, 0xF8) else Color.argb(0x33, 0x1A, 0x73, 0xE8)
    private val committedColor = if (night) Color.rgb(0x9A, 0xA4, 0xB2) else Color.rgb(0x5F, 0x63, 0x68)
    private val chipTextColor = if (night) Color.rgb(0xF1, 0xF3, 0xF4) else Color.rgb(0x1F, 0x23, 0x28)
    private val chipBgColor = if (night) Color.argb(0x28, 0x8A, 0xB4, 0xF8) else Color.argb(0x18, 0x1A, 0x73, 0xE8)
    private val dividerColor = if (night) Color.argb(0x40, 0xFF, 0xFF, 0xFF) else Color.argb(0x26, 0x00, 0x00, 0x00)

    private val locBuf = IntArray(2)
    private var currentOffer: StylusCorrectionPlanner.Offer? = null

    init {
        orientation = HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        visibility = GONE
        val padH = dp(8)
        val padV = dp(4)
        setPadding(padH, padV, padH, padV)
        elevation = 6f * density
        background = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = 20f * density
            setColor(bgColor)
            setStroke(dp(1), borderColor)
        }
        isClickable = true
        isFocusable = false
    }

    val activeOffer: StylusCorrectionPlanner.Offer? get() = currentOffer

    fun isShowing(): Boolean = visibility == VISIBLE && currentOffer != null

    fun show(
        offer: StylusCorrectionPlanner.Offer,
        inkBounds: FloatArray?,
        containerWidth: Int,
        containerHeight: Int,
        onPick: (String) -> Unit,
        onDismiss: () -> Unit,
    ) {
        currentOffer = offer
        removeAllViews()

        // 当前已上屏结果标签（低对比度提示，便于核对）
        val head = TextView(context).apply {
            text = offer.committed
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            setTextColor(committedColor)
            setPadding(dp(6), dp(4), dp(6), dp(4))
            maxLines = 1
        }
        addView(head)

        // 竖向分割线
        val div = View(context).apply {
            setBackgroundColor(dividerColor)
            layoutParams = LayoutParams(dp(1), dp(18)).apply {
                setMargins(dp(2), 0, dp(4), 0)
            }
        }
        addView(div)

        // 备选候选按钮
        for (alt in offer.alternatives) {
            val chip = TextView(context).apply {
                text = alt
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
                typeface = Typeface.DEFAULT_BOLD
                setTextColor(chipTextColor)
                gravity = Gravity.CENTER
                minWidth = dp(34)
                minHeight = dp(32)
                setPadding(dp(9), dp(4), dp(9), dp(4))
                maxLines = 1
                background = GradientDrawable().apply {
                    shape = GradientDrawable.RECTANGLE
                    cornerRadius = 14f * density
                    setColor(chipBgColor)
                }
                layoutParams = LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT).apply {
                    setMargins(dp(3), 0, dp(3), 0)
                }
                isClickable = true
                setOnClickListener { onPick(alt) }
            }
            addView(chip)
        }

        // 关闭按钮
        val close = TextView(context).apply {
            text = "✕"
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            setTextColor(committedColor)
            gravity = Gravity.CENTER
            minWidth = dp(28)
            minHeight = dp(28)
            setPadding(dp(6), dp(4), dp(6), dp(4))
            isClickable = true
            setOnClickListener { onDismiss() }
        }
        addView(close)

        val maxW = (containerWidth - dp(24)).coerceAtLeast(dp(120))
        measure(
            MeasureSpec.makeMeasureSpec(maxW, MeasureSpec.AT_MOST),
            MeasureSpec.makeMeasureSpec(dp(64), MeasureSpec.AT_MOST),
        )
        val (x, y) = StylusCorrectionPlanner.computeAnchorPosition(
            inkBounds = inkBounds,
            barWidth = measuredWidth.coerceAtLeast(dp(120)),
            barHeight = measuredHeight.coerceAtLeast(dp(40)),
            containerWidth = containerWidth,
            containerHeight = containerHeight,
            marginPx = dp(12),
            gapPx = dp(12),
            safeTopPx = dp(48),
        )
        val lp = (layoutParams as? FrameLayout.LayoutParams)
            ?: FrameLayout.LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT)
        lp.gravity = Gravity.TOP or Gravity.START
        lp.leftMargin = x
        lp.topMargin = y
        layoutParams = lp
        visibility = VISIBLE
        requestLayout()
    }

    fun dismiss() {
        currentOffer = null
        if (visibility != GONE) {
            visibility = GONE
            removeAllViews()
        }
    }

    /** 判断窗口级触控事件是否命中当前可见的悬浮纠错条（命中时放行给按钮点击，不落墨）。 */
    fun containsWindowEvent(event: MotionEvent): Boolean {
        if (!isShowing()) return false
        val w = width.takeIf { it > 0 } ?: measuredWidth
        val h = height.takeIf { it > 0 } ?: measuredHeight
        if (w <= 0 || h <= 0) return false
        val lp = layoutParams as? FrameLayout.LayoutParams
        val left: Float
        val top: Float
        if (width > 0 && height > 0) {
            getLocationInWindow(locBuf)
            left = locBuf[0].toFloat()
            top = locBuf[1].toFloat()
        } else if (lp != null) {
            left = lp.leftMargin.toFloat()
            top = lp.topMargin.toFloat()
        } else {
            return false
        }
        val pad = dp(6).toFloat()
        val x = event.x
        val y = event.y
        return x >= left - pad && x <= left + w + pad && y >= top - pad && y <= top + h + pad
    }

    private fun dp(value: Int): Int = (value * density + 0.5f).toInt()
}
