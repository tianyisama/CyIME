package com.kingzcheung.xime.model

import com.kingzcheung.xime.ui.keyboard.KeySlide
import com.kingzcheung.xime.ui.keyboard.KeySlides
import com.kingzcheung.xime.ui.keyboard.CornerInputChoice
import com.kingzcheung.xime.ui.keyboard.SpaceHoldAction
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** 「更多配置」：每题从现在的设置开始，只改点过的项；自己调过的字号、只开声音这类不在选项里的值照原样保留。 */
class SetupMoreTest {
    private val now = SetupMoreChoices(SpaceHoldAction.CURSOR, deleteSkipsAssociation = false, clearBeforeCursorOnly = false,
        textSize = TextSizeChoice.STANDARD, feedback = FeedbackChoice.SOUND_AND_VIBRATION, glass = false, autoPunctuation = false)

    @Test fun nothingTappedChangesNothing() {
        assertTrue(SetupMore.changes(now, now).isEmpty())
    }

    @Test fun onlyTappedItemsAreListed() {
        val changes = SetupMore.changes(now, now.copy(spaceHold = SpaceHoldAction.VOICE_TOGGLE, glass = true))
        assertEquals(listOf("长按空格键的操作已设为「语音开关」。", "已开启「玻璃效果」。"), changes)
    }

    @Test fun defaultsMatchStandardSize() {
        // 新装：候选字 19、按键字号 120% 是「标准」，不会被当成自己调过。
        assertEquals(TextSizeChoice.STANDARD, SetupMore.textSizeOf(19, 1.2f))
        assertEquals(TextSizeChoice.LARGE, SetupMore.textSizeOf(22, 1.4f))
        assertEquals(TextSizeChoice.CUSTOM, SetupMore.textSizeOf(19, 1.0f))
        assertEquals(TextSizeChoice.CUSTOM, SetupMore.textSizeOf(24, 1.2f))
    }

    @Test fun customSizeIsKeptAndListed() {
        assertEquals(listOf(TextSizeChoice.STANDARD, TextSizeChoice.LARGE, TextSizeChoice.CUSTOM),
            SetupMore.textSizeChoices(TextSizeChoice.CUSTOM))
        assertEquals(listOf(TextSizeChoice.STANDARD, TextSizeChoice.LARGE), SetupMore.textSizeChoices(TextSizeChoice.LARGE))
        // 从「大字」改回「保持现在的」不算要写的改动。
        val custom = now.copy(textSize = TextSizeChoice.CUSTOM)
        assertTrue(SetupMore.changes(now.copy(textSize = TextSizeChoice.LARGE), custom).isEmpty())
    }

    @Test fun soundOnlyAppearsOnlyWhenCurrent() {
        assertEquals(FeedbackChoice.SOUND_ONLY, SetupMore.feedbackOf(sound = true, vibration = false))
        assertEquals(FeedbackChoice.NONE, SetupMore.feedbackOf(sound = false, vibration = false))
        assertTrue(FeedbackChoice.SOUND_ONLY !in SetupMore.feedbackChoices(FeedbackChoice.SOUND_AND_VIBRATION))
        assertTrue(FeedbackChoice.SOUND_ONLY in SetupMore.feedbackChoices(FeedbackChoice.SOUND_ONLY))
    }

    @Test fun newQuestionsStartFromDefaults() {
        // 新加的四题默认值就是设置的默认值：角标滑动、不反转、不滑行、有取消按钮；不点就不改。
        assertEquals(CornerInputChoice.SWIPE, now.corner)
        assertEquals(false, now.reverseSwipe)
        assertEquals(GlideChoice.OFF, now.glide)
        assertEquals(true, now.cancelButton)
    }

    /** 12-13 起键上滑动按键盘选：开滑行只改英文键盘、中文字母键盘，角标方式照存（别的键盘还按它输入角标）。 */
    @Test fun glideOnlyChangesItsKeyboards() {
        val glide = now.copy(glide = GlideChoice.BOTH)
        assertEquals(listOf("滑行输入已设为「中英文滑行」，开了滑行的键盘角标改为长按输入。"), SetupMore.changes(now, glide))
        val after = SetupMore.slidesAfter(KeySlides(), GlideChoice.BOTH, cornerSymbolInput = true)
        assertEquals(KeySlide.GLIDE, after.chineseLetters)
        assertEquals(KeySlide.GLIDE, after.otherLetters)
        assertEquals(KeySlides().t9, after.t9)
        assertEquals(KeySlides().merged, after.merged)
        // 九键、合并键还在用角标：角标方式照常问。
        assertTrue(MoreQuestion.CORNER in SetupMore.shown(SetupMoreFacts(now), glide))
        // 关掉滑行：用滑行的键盘回到角标（角标符号关着就是「关」）。
        val back = SetupMore.slidesAfter(after, GlideChoice.OFF, cornerSymbolInput = true)
        assertEquals(KeySlide.CORNER, back.chineseLetters)
        assertEquals(KeySlide.CORNER, back.otherLetters)
    }

    @Test fun reverseAndCancelButtonAreListed() {
        assertEquals(listOf("已开启「反转上下滑方向」。上滑输入上角标，下滑输入下角标，删除键的滑动方向同步反转。",
            "已隐藏取消键，候选词从左侧开始排列。"),
            SetupMore.changes(now, now.copy(reverseSwipe = true, cancelButton = false)))
    }

    @Test fun chineseOnlyGlideAppearsOnlyWhenCurrent() {
        assertEquals(GlideChoice.CHINESE, GlideChoice.of(english = false, chinese = true))
        assertTrue(GlideChoice.CHINESE !in SetupMore.glideChoices(GlideChoice.OFF))
        assertTrue(GlideChoice.CHINESE in SetupMore.glideChoices(GlideChoice.CHINESE))
    }

    /** 12-13：角标方式只在键上滑动还是「角标」的键盘上管用；没有这样的键盘或角标符号关着就不问。 */
    @Test fun cornerQuestionOnlyWhereSomeKeyboardUsesCorners() {
        val noCorner = KeySlides(chineseLetters = KeySlide.HANDWRITING, merged = KeySlide.STROKE,
            t9 = KeySlide.GLIDE, otherLetters = KeySlide.CURSOR)
        assertTrue(MoreQuestion.CORNER !in SetupMore.shown(SetupMoreFacts(now, keySlides = noCorner), now))
        // 合并键选「滑出键上的字」时上下滑还是角标。
        assertTrue(MoreQuestion.CORNER in SetupMore.shown(SetupMoreFacts(now, keySlides = noCorner.copy(merged = KeySlide.KEY_LETTERS)), now))
        // 只有中文字母键盘在用角标，这页又给它开了中文滑行：不再有键盘用角标。
        val onlyChinese = noCorner.copy(chineseLetters = KeySlide.CORNER)
        assertTrue(MoreQuestion.CORNER in SetupMore.shown(SetupMoreFacts(now, keySlides = onlyChinese), now))
        assertTrue(MoreQuestion.CORNER !in SetupMore.shown(SetupMoreFacts(now, keySlides = onlyChinese),
            now.copy(glide = GlideChoice.BOTH)))
        assertTrue(MoreQuestion.CORNER in SetupMore.shown(SetupMoreFacts(now), now))
        assertTrue(MoreQuestion.CORNER !in SetupMore.shown(SetupMoreFacts(now, cornerSymbolInput = false), now))
    }

    /** 12-13：候选栏右侧「经典」时左边不画「‹」，不问取消键；「默认」「右侧收起」问。 */
    @Test fun cancelQuestionFollowsRightKey() {
        com.kingzcheung.xime.settings.CandidateRightKey.entries.forEach { mode ->
            assertEquals(mode != com.kingzcheung.xime.settings.CandidateRightKey.CLOSE,
                MoreQuestion.CANCEL_BUTTON in SetupMore.shown(SetupMoreFacts(now, candidateRightKey = mode), now))
        }
    }
}
