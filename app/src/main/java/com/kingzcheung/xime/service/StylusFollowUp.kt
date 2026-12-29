package com.kingzcheung.xime.service

import com.kingzcheung.xime.handwriting.StrokePoint
import kotlin.math.hypot
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * 笔直接写在输入框里：认完一个字先不结束系统的手写状态，等一会儿，接着写的下一个字第一笔才不丢（#1202）。
 * 马上结束的话，系统要过一小会儿才重新把笔交给我们，这时落下的第一笔谁也没收到。
 *
 * 代价：等的这段时间里用笔点别处，那一下也进了墨迹窗。所以单独一个点、又离刚写的字远的，当成点别处：
 * 不认成标点，马上结束手写，下一下就能点到（他 12-22 同意）。离得近的点照样认（字的第一笔、句点）。
 */
internal class StylusFollowUp(private val scope: CoroutineScope, private val waitMs: Long = WAIT_MS) {
    private var job: Job? = null

    /** 刚写完的那个字占的地方（左、上、右、下，墨迹窗坐标）；没在等下一个字时为 null。 */
    private var last: FloatArray? = null

    /** 上屏了一个字：[ink] 是它的笔迹，过 [customWaitMs] 没接着写（[writing] 为假）才 [finish]。 */
    fun wait(
        ink: List<List<StrokePoint>>,
        writing: () -> Boolean,
        customWaitMs: Long = waitMs,
        finish: () -> Unit,
    ) {
        job?.cancel()
        last = bounds(ink)
        job = scope.launch {
            delay(customWaitMs)
            // 正写着下一个字：那个字认完会再走到这里。
            if (!writing()) {
                last = null
                finish()
            }
        }
    }

    /** 等下一个字的时候来的这几笔，是不是用笔点了别处。 */
    fun isTapElsewhere(ink: List<List<StrokePoint>>, density: Float): Boolean {
        val near = last ?: return false
        val stroke = ink.singleOrNull() ?: return false
        val start = stroke.firstOrNull() ?: return false
        if (stroke.any { hypot(it.x - start.x, it.y - start.y) > TAP_SLOP_DP * density }) return false
        val margin = maxOf(near[2] - near[0], near[3] - near[1], NEAR_DP * density)
        return start.x < near[0] - margin || start.x > near[2] + margin || start.y < near[1] - margin || start.y > near[3] + margin
    }

    /** 手写结束了（系统结束、换框、重新开始）。 */
    fun cancel() {
        job?.cancel()
        job = null
        last = null
    }

    private fun bounds(ink: List<List<StrokePoint>>): FloatArray? {
        val points = ink.flatten()
        if (points.isEmpty()) return null
        return floatArrayOf(points.minOf { it.x }, points.minOf { it.y }, points.maxOf { it.x }, points.maxOf { it.y })
    }

    companion object {
        const val WAIT_MS = 1500L
        private const val TAP_SLOP_DP = 6f
        private const val NEAR_DP = 56f
    }
}
