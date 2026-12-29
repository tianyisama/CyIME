package com.kingzcheung.xime.ui.keyboard

import com.kingzcheung.xime.handwriting.HandwritingCandidate
import com.kingzcheung.xime.handwriting.OverlappedHandwritingRecognizer
import com.kingzcheung.xime.handwriting.OverlappedHandwritingRecognizer.Segment
import org.junit.Assert.*
import org.junit.Test

class HandwritingCandidateQueueTest {
    private fun segment(vararg chars: String) = Segment(0, 1, chars.mapIndexed { i, s -> HandwritingCandidate(s, 0.9f / (i + 1)) })

    // v1.3「暃」标准笔迹的整字前四名及胜出的四段，省略无关的切分路径。
    private fun feiSegments(hidden: Set<String> = emptySet()): List<Segment> {
        val strokes = List(12) { listOf(it.toFloat() to 0f) }
        return OverlappedHandwritingRecognizer().recognize(strokes, List(12) { 0L }) { seg, _ ->
            val start = seg.first().first().first.toInt()
            when (start to start + seg.size) {
                0 to 12 -> listOf(HandwritingCandidate("罪", .25494f), HandwritingCandidate("晶", .22702f),
                    HandwritingCandidate("最", .10350f), HandwritingCandidate("暃", .07656f))
                0 to 5 -> listOf(HandwritingCandidate("早", .83048f), HandwritingCandidate("旱", .15289f))
                5 to 10 -> listOf(HandwritingCandidate("式", .97509f), HandwritingCandidate("或", .00934f))
                10 to 11 -> listOf(HandwritingCandidate("一", .82936f))
                11 to 12 -> listOf(HandwritingCandidate("一", .84665f))
                else -> emptyList()
            }.filterNot { it.char in hidden }
        }.segments
    }

    @Test fun wholeCharacterFromPreviewCommitsOnceWithEarlierWritingAndNoLateDuplicate() {
        val queue = HandwritingCandidateQueue()
        val ink = feiSegments()
        queue.append(listOf(segment("我")))
        queue.preview(ink)
        assertEquals("我早式一一", queue.candidates.first())
        assertEquals("我暃", queue.select(queue.candidates.indexOf("我暃")))
        queue.append(ink)
        assertNull(queue.select(0))
        assertEquals(0, queue.size)
    }

    @Test fun wholeChoiceReplacesOnlyItsInkAndRespectsFilteringAndDeletion() {
        val queue = HandwritingCandidateQueue()
        queue.append(listOf(segment("𠀀")))
        queue.preview(feiSegments(setOf("暃")))
        assertFalse(queue.candidates.any { "暃" in it })
        queue.append(feiSegments())
        queue.append(listOf(segment("好")))
        assertEquals("𠀀早式一一好", queue.candidates.first())
        assertTrue("𠀀暃好" in queue.candidates)
        queue.deleteLast()
        assertEquals("𠀀暃", queue.select(queue.candidates.indexOf("𠀀暃")))
        assertNull(queue.select(0))
        queue.append(feiSegments())
        queue.deleteLast()
        assertFalse("暃" in queue.candidates)
        assertEquals("早式一", queue.confirmAll())
    }

    @Test fun lowScoringWholeDoesNotDisplaceTheTopThreePhrasesOrExceedTheMenuLimit() {
        val queue = HandwritingCandidateQueue()
        val parts = listOf(segment("火", "伙", "伙计", "灭", "人"),
            segment("召", "招", "昭", "刀", "日").copy(startStroke = 1))
        queue.append(parts)
        val top = queue.candidates.take(3)
        queue.clear()
        queue.append(listOf(parts.first(), parts.last().copy(wholeCandidates = listOf(HandwritingCandidate("炤", .06f)))))
        assertEquals(top, queue.candidates.take(3))
        assertEquals(20, queue.candidates.size)
        assertEquals("炤", queue.select(queue.candidates.indexOf("炤")))
    }
    /** #1295：开着「繁體輸出」时候选显示、点选、空格上屏的都是正体；排序照旧按简体，转完重了的合成一条。 */
    @Test fun traditionalOutputShowsAndCommitsConvertedTextKeepingTheSimplifiedRanking() {
        val table = mapOf('们' to '們', '发' to '發', '这' to '這', '个' to '個', '后' to '後')
        var converting = true
        var calls = 0
        val queue = HandwritingCandidateQueue(output = {
            if (!converting) null else { text: String -> calls++; text.map { table[it] ?: it }.joinToString("") }
        })
        queue.append(listOf(segment("你", "他")))
        queue.append(listOf(segment("们", "好")))
        assertEquals("你們", queue.candidates.first())
        assertTrue(queue.candidates.containsAll(listOf("他們", "你好")))
        assertFalse(queue.candidates.any { '们' in it })
        // 同一份候选反复读不重转（候选栏每次重组都读）
        val before = calls
        repeat(3) { queue.candidates }
        assertEquals(before, calls)
        assertEquals("他們", queue.select(queue.candidates.indexOf("他們")))
        // 简体里不同、转完相同的（发 / 發）只留一条，下标和显示的一致
        queue.append(listOf(segment("发", "發", "友")))
        assertEquals(listOf("發", "友"), queue.candidates)
        assertEquals("友", queue.select(1))
        // 关掉繁体输出：原样
        converting = false
        queue.append(listOf(segment("这", "个")))
        assertEquals("这", queue.confirmAll())
        // 预览（边写边识别）也转
        converting = true
        queue.newInk()
        queue.preview(listOf(segment("后", "候")))
        assertEquals("後", queue.candidates.first())
        assertEquals("後", queue.confirmAll())
    }

    @Test fun sequentialWritingOffersWholePhraseAndCommitsOnce() {
        val queue = HandwritingCandidateQueue()
        queue.append(listOf(segment("你", "他")))
        queue.append(listOf(segment("好", "们")))
        assertEquals("你好", queue.candidates.first())
        assertTrue(queue.candidates.containsAll(listOf("你们", "他好", "他们")))
        assertEquals("他们", queue.select(queue.candidates.indexOf("他们")))
        assertTrue(queue.candidates.isEmpty())
        assertEquals(0, queue.size)
        assertNull(queue.select(0))
    }
    @Test fun deleteOnlyRemovesLastUnconfirmedCharacter() {
        val queue = HandwritingCandidateQueue()
        queue.append(listOf(segment("我", "找"), segment("们", "这"), segment("好")))
        queue.deleteLast()
        assertEquals("我们", queue.candidates.first())
        assertEquals("我这", queue.select(queue.candidates.indexOf("我这")))
        assertNull(queue.select(0))
    }
    @Test fun explicitConfirmationFlushesAllAndCancellationFlushesNone() {
        val queue = HandwritingCandidateQueue()
        queue.append(listOf(segment("我"), segment("这")))
        assertEquals("我这", queue.confirmAll())
        assertEquals("", queue.confirmAll())
        queue.append(listOf(segment("字")))
        queue.clear()
        assertTrue(queue.candidates.isEmpty())
    }
    @Test fun invalidSelectionPreservesWritingAndSearchRemainsBounded() {
        val queue = HandwritingCandidateQueue()
        queue.append(List(10) { segment("中", "国", "文", "字") })
        assertNull(queue.select(-1))
        assertEquals(10, queue.size)
        assertTrue(queue.candidates.size <= 20)
        assertTrue(queue.candidates.all { it.length == 10 })
    }
    @Test fun previewShowsWritingInProgressWithoutTouchingConfirmedCharacters() {
        val queue = HandwritingCandidateQueue()
        queue.append(listOf(segment("你", "他")))
        queue.preview(listOf(segment("好", "们")))
        assertEquals("你好", queue.candidates.first())
        assertEquals(1, queue.size)
        // 撤掉预览回到已认好的字；正式结果替换预览
        queue.preview(emptyList())
        assertEquals("你", queue.candidates.first())
        queue.preview(listOf(segment("们")))
        queue.append(listOf(segment("好")))
        assertEquals("你好", queue.candidates.first())
        assertEquals(2, queue.size)
    }
    @Test fun pickingAPreviewCommitsItAndDropsTheLateResultOfTheSameInk() {
        val queue = HandwritingCandidateQueue()
        queue.preview(listOf(segment("字", "宇")))
        assertEquals("宇", queue.select(1))
        // 停顿那次识别抢在清板前回来：不再出现
        queue.append(listOf(segment("字", "宇")))
        queue.preview(listOf(segment("字")))
        assertTrue(queue.candidates.isEmpty())
        queue.newInk()
        queue.preview(listOf(segment("好")))
        assertEquals("好", queue.candidates.first())
    }
    @Test fun pickingAConfirmedCandidateDoesNotBlockTheNextResult() {
        val queue = HandwritingCandidateQueue()
        queue.append(listOf(segment("你")))
        assertEquals("你", queue.select(0))
        queue.append(listOf(segment("好")))
        assertEquals("好", queue.candidates.first())
    }
    @Test fun joinedSegmentReplacesTheUnconfirmedTail() {
        val queue = HandwritingCandidateQueue()
        queue.append(listOf(segment("我")))
        queue.append(listOf(segment("广", "厂")))
        val tail = queue.tail()!!
        val joined = Segment(0, 2, listOf(HandwritingCandidate("庐", .3f)), joins = tail, separate = listOf(HandwritingCandidate("尸", .7f)))
        queue.preview(listOf(joined))
        assertEquals("我庐", queue.candidates.first())
        queue.append(listOf(joined))
        assertEquals("我庐", queue.candidates.first())
        assertEquals(2, queue.size)
    }

    @Test fun joinedSegmentFallsBackWhenTheTailIsGone() {
        val queue = HandwritingCandidateQueue()
        queue.append(listOf(segment("广")))
        val tail = queue.tail()!!
        queue.confirmAll()
        queue.append(listOf(Segment(0, 2, listOf(HandwritingCandidate("庐", .3f)), joins = tail, separate = listOf(HandwritingCandidate("尸", .7f)))))
        assertEquals("尸", queue.candidates.first())
        assertEquals(1, queue.size)
    }
}
