package com.kingzcheung.xime.keyboard

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.graphics.vector.PathBuilder
import androidx.compose.ui.graphics.vector.path
import androidx.compose.ui.unit.dp

/**
 * 滑行输入的图标：一排三个键，一条手指轨迹从第一个键滑到第二个键再甩出去，末端一个圆点是手指。
 *
 * 为什么不用 Material 的 Gesture（波浪线）：它看着就是「随手画一笔」，和手写一模一样（用户 12-14
 * 「滑行输入和手写的图标完全一样」）。规矩：手写一律用笔（Material Draw），滑行一律用这个图标，
 * 工具栏、菜单、设置页都从这里取，不在别处另画。
 *
 * 画法照 Material TwoTone：24 视框、2 dp 边距、描边 1.8–2，键里填 30% 的底色，和工具栏里其他 TwoTone 图标一个分量。
 */
internal val GlideTypingIcon: ImageVector by lazy {
    val black = SolidColor(Color.Black)
    // 三个键：x 2–7.4 / 9.3–14.7 / 16.6–22，y 14–21（描边压在里面 0.9）。
    val keys: List<Pair<Float, Float>> = listOf(2f to 7.4f, 9.3f to 14.7f, 16.6f to 22f)
    fun PathBuilder.key(left: Float, right: Float) {
        val l = left + 0.9f; val r = right - 0.9f; val t = 14.9f; val b = 20.1f; val c = 1f
        moveTo(l + c, t); lineTo(r - c, t)
        arcTo(c, c, 0f, isMoreThanHalf = false, isPositiveArc = true, x1 = r, y1 = t + c)
        lineTo(r, b - c)
        arcTo(c, c, 0f, isMoreThanHalf = false, isPositiveArc = true, x1 = r - c, y1 = b)
        lineTo(l + c, b)
        arcTo(c, c, 0f, isMoreThanHalf = false, isPositiveArc = true, x1 = l, y1 = b - c)
        lineTo(l, t + c)
        arcTo(c, c, 0f, isMoreThanHalf = false, isPositiveArc = true, x1 = l + c, y1 = t)
        close()
    }
    ImageVector.Builder("GlideTyping", 24.dp, 24.dp, 24f, 24f)
        // 键的浅色底（TwoTone 的那一层）。
        .path(fill = black, fillAlpha = 0.3f) { keys.forEach { (l, r) -> key(l, r) } }
        // 键的轮廓。
        .path(fill = null, stroke = black, strokeLineWidth = 1.8f, strokeLineJoin = StrokeJoin.Round) {
            keys.forEach { (l, r) -> key(l, r) }
        }
        // 手指轨迹：落在第一个键顶上，弹到第二个键，再往右上甩出去。
        .path(fill = null, stroke = black, strokeLineWidth = 2f, strokeLineCap = StrokeCap.Round,
            strokeLineJoin = StrokeJoin.Round) {
            moveTo(4.7f, 14.9f)
            quadTo(8.35f, 1.5f, 12f, 14.9f)
            quadTo(14.4f, 4.5f, 18.3f, 4.2f)
        }
        // 手指：轨迹末端的实心圆点。
        .path(fill = black) {
            moveTo(19.5f, 1.7f)
            arcTo(2.3f, 2.3f, 0f, isMoreThanHalf = true, isPositiveArc = true, x1 = 19.5f, y1 = 6.3f)
            arcTo(2.3f, 2.3f, 0f, isMoreThanHalf = true, isPositiveArc = true, x1 = 19.5f, y1 = 1.7f)
            close()
        }
        .build()
}
