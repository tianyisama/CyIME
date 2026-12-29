package com.kingzcheung.xime.rime

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class RejectedCommitTest {
    @Test fun onlyTheLastFullyRemovedWordWithinTheWindowQualifies() {
        var now = 1L
        val tracker = RejectedCommit { now }
        tracker.composing("miao")
        tracker.committed("喵", true)
        now += 5_001
        assertNull(tracker.beforeBackspace("喵", false))
        tracker.composing("miao")
        tracker.committed("喵", true)
        assertEquals("喵", tracker.beforeBackspace("喵", false))
        assertNull(tracker.retryFor("妙") { it })
        assertEquals("miao\n喵\n", tracker.retryFor("喵") { it })
        now += 5_001
        assertNull(tracker.retryFor("喵") { it })
    }

    @Test fun repeatedRejectionsAreLocalBoundedAndCanBeOverridden() {
        val tracker = RejectedCommit { 1L }
        fun reject(text: String, spelling: String = "miao"): String? {
            tracker.composing(spelling)
            tracker.committed(text, true)
            tracker.delivered(text)
            assertEquals(text, tracker.beforeBackspace(text, false))
            return tracker.retryFor(text) { it }
        }
        assertEquals("miao\n喵\n", reject("喵"))
        assertEquals("miao\n秒\n喵\n", reject("秒"))
        assertEquals("miao\n苗\n秒\n喵\n", reject("苗"))
        assertEquals("miao\n庙\n苗\n秒\n", reject("庙"))
        assertEquals("miao\n秒\n", reject("秒"))
        assertEquals("m\n吗\n", reject("吗", "m"))
        tracker.clear()
        assertNull(tracker.retryFor("吗") { it })
        reject("苗")
        tracker.delivered("外部输入")
        assertNull(tracker.retryFor("苗") { it })
    }

    @Test fun onlyAnAcceptedCommitAtItsOriginalPositionCanBeRejected() {
        val tracker = RejectedCommit { 1L }
        tracker.committed("秒", true)
        assertEquals(0, tracker.editorLength())
        tracker.delivered("秒")
        tracker.confirmPosition("秒", "一秒")
        assertNull(tracker.beforeBackspace("两秒", false))
        tracker.committed("秒", true)
        tracker.delivered("秒")
        tracker.delivered("秒")
        assertEquals(0, tracker.editorLength())
        tracker.committed("秒", true)
        tracker.delivered("秒")
        tracker.confirmPosition("秒", "一秒")
        assertEquals("秒", tracker.beforeBackspace("一秒", false))
    }

    @Test fun backspacingTheWholeCommitUnlearnsItOnce() {
        val tracker = RejectedCommit()
        tracker.committed("语言机按", learned = true)
        assertNull(tracker.beforeBackspace("你好语言机按", false))
        assertNull(tracker.beforeBackspace("你好语言机", false))
        assertNull(tracker.beforeBackspace("你好语言", false))
        assertEquals("语言机按", tracker.beforeBackspace("你好语", false))
        // 删过头不再减第二次。
        assertNull(tracker.beforeBackspace("你好", false))
        assertEquals(0, tracker.neededLength())
    }

    @Test fun deletingOnlyTheTailKeepsTheLearning() {
        val tracker = RejectedCommit()
        tracker.committed("通话", learned = true)
        assertNull(tracker.beforeBackspace("通话", false))
        // 删了「话」后又打了别的字：光标前不再是「通」，作废。
        assertNull(tracker.beforeBackspace("通化", false))
        assertNull(tracker.beforeBackspace("通", false))
    }

    @Test fun somethingTypedAfterTheCommitCancelsIt() {
        val tracker = RejectedCommit()
        tracker.committed("测完了吗", learned = true)
        assertNull(tracker.beforeBackspace("测完了吗？", false))
        assertNull(tracker.beforeBackspace("测完了吗", false))
        assertEquals(0, tracker.neededLength())
    }

    @Test fun incognitoAndNonChineseCommitsAreNotTracked() {
        val tracker = RejectedCommit()
        tracker.committed("怪词", learned = false)
        assertEquals(0, tracker.neededLength())
        tracker.committed("，", learned = true)
        assertEquals(0, tracker.neededLength())
        tracker.committed("hello", learned = true)
        assertEquals(0, tracker.neededLength())
    }

    @Test fun selectionOrMissingTextCancels() {
        val tracker = RejectedCommit()
        tracker.committed("房地产", learned = true)
        assertNull(tracker.beforeBackspace("房地产", true))
        assertEquals(0, tracker.neededLength())
        tracker.committed("房地产", learned = true)
        assertNull(tracker.beforeBackspace(null, false))
        assertEquals(0, tracker.neededLength())
    }

    @Test fun clearingTheFieldRightAfterTheCommitUnlearnsIt() {
        val tracker = RejectedCommit()
        tracker.committed("上市公司", learned = true)
        assertEquals("上市公司", tracker.beforeClear("我们上市公司"))
        tracker.committed("上市公司", learned = true)
        assertNull(tracker.beforeClear("上市公司了"))
    }

    @Test fun punctuationCommittedWithTheWordIsTrimmed() {
        val tracker = RejectedCommit()
        tracker.committed("你好，", learned = true)
        assertNull(tracker.beforeBackspace("你好，", false))
        assertNull(tracker.beforeBackspace("你好", false))
        assertEquals("你好", tracker.beforeBackspace("你", false))
    }

    @Test fun supplementaryCharactersCountAsOneBackspace() {
        val tracker = RejectedCommit()
        val rare = String(Character.toChars(0x20000)) + "字"
        tracker.committed(rare, learned = true)
        assertNull(tracker.beforeBackspace(rare, false))
        assertEquals(rare, tracker.beforeBackspace(String(Character.toChars(0x20000)), false))
    }
}
