package com.kingzcheung.xime.ui.keyboard

import com.kingzcheung.xime.settings.InputLanguage
import com.kingzcheung.xime.settings.InputLayout
import com.kingzcheung.xime.settings.LayoutKeyProbe
import com.kingzcheung.xime.settings.LayoutKind
import com.kingzcheung.xime.settings.LayoutTraits
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 键上滑动按键盘选（他 12-08「我的键盘滑动只能有一种功能」；12-13「不同语言、不同键盘被一起锁住是 bug」）。
 * 守的是：一个键盘上同时只有一种滑动；改一个键盘不动别的键盘；升级后每个键盘和 1.16.11 实际手感一样；只改旧开关的地方也换算得对。
 */
class KeySlidesTest {
    private val probe = object : LayoutKeyProbe {
        override fun tapsLowercaseLetters(layoutId: String) = layoutId.startsWith("custom")
        override fun hasMergedKeys(layoutId: String) = layoutId.startsWith("custom")
    }
    private fun traits(layout: InputLayout) = LayoutTraits.of(layout, probe)
    private val qwerty = traits(InputLayout.QWERTY)
    private val t9 = traits(InputLayout.T9)
    private val k14 = traits(InputLayout.MERGED14)
    private val custom18 = traits(InputLayout("custom_pinyin_x", "自建十八键", LayoutKind.MERGED))
    private val flags = LegacySlideFlags(false, false, false, false, true, false, false, false)

    @Test fun keyboardIsDecidedByWhatIsOnTheKeysNotByName() {
        assertEquals(SlideKeyboard.CHINESE_LETTERS, SlideKeyboard.of(InputLanguage.CHINESE, false, true, qwerty))
        assertEquals(SlideKeyboard.MERGED, SlideKeyboard.of(InputLanguage.CHINESE, false, true, k14))
        assertEquals(SlideKeyboard.MERGED, SlideKeyboard.of(InputLanguage.CHINESE, false, true, custom18))
        assertEquals(SlideKeyboard.T9, SlideKeyboard.of(InputLanguage.CHINESE, false, true, t9))
        // 中文键盘切到英文（ascii）、英文语言：英文键盘那一行，和中文那一行互不相干。
        assertEquals(SlideKeyboard.OTHER_LETTERS, SlideKeyboard.of(InputLanguage.CHINESE, true, true, qwerty))
        assertEquals(SlideKeyboard.OTHER_LETTERS, SlideKeyboard.of(InputLanguage.ENGLISH, false, true, qwerty))
        // 假名九键、注音、笔画、手写、数字和符号页：没有这个选择（GitHub 999 假名九键被笔画滑动占走）。
        assertNull(SlideKeyboard.of(InputLanguage.JAPANESE, false, true, traits(InputLayout.KANA)))
        assertNull(SlideKeyboard.of(InputLanguage.CHINESE, false, true, traits(InputLayout.ZHUYIN)))
        assertNull(SlideKeyboard.of(InputLanguage.CHINESE, false, true, traits(InputLayout.STROKE)))
        assertNull(SlideKeyboard.of(InputLanguage.CHINESE, false, false, qwerty))
    }

    @Test fun oneKeyboardOnlyEverRunsOneSlide() {
        val all = KeySlides(KeySlide.GLIDE, KeySlide.STROKE, KeySlide.KEY_LETTERS, KeySlide.CURSOR)
        val prefs = KeyboardInputPreferences(keySlides = all).withLegacyFromSlides()
        for (kb in SlideKeyboard.entries) {
            val view = prefs.forSlideKeyboard(kb)
            val on = listOf(view.glideTyping, view.chineseGlideTyping, view.t9GlideTyping, view.t9FlickLetters,
                view.fourteenLetterSwipe, view.strokeAssistSlide, view.keyboardHandwriting,
                view.cursorGesture == CursorGestureMode.KEYBOARD).count { it }
            assertEquals("$kb 上只能有一种", 1, on)
            assertTrue("$kb 没选角标，角标改长按", view.cornersOnLongPress)
        }
        val none = prefs.forSlideKeyboard(null)
        assertFalse(none.strokeAssistSlide || none.chineseGlideTyping || none.keyboardHandwriting || none.t9FlickLetters)
        assertFalse(none.cornersOnLongPress)
    }

    @Test fun mergedKeyLettersKeepCornersOnSwipe() {
        val view = KeyboardInputPreferences().forSlideKeyboard(SlideKeyboard.MERGED)
        assertTrue(view.fourteenLetterSwipe)
        assertFalse(view.cornersOnLongPress)
    }

    @Test fun choosingOnOneKeyboardLeavesTheOthersAlone() {
        val before = KeyboardInputPreferences(keySlides = KeySlides(otherLetters = KeySlide.GLIDE)).withLegacyFromSlides()
        val after = before.withKeySlide(SlideKeyboard.T9, KeySlide.STROKE)
        assertEquals(KeySlide.GLIDE, after.keySlides.otherLetters)
        assertEquals(KeySlide.CORNER, after.keySlides.chineseLetters)
        assertEquals(KeySlide.KEY_LETTERS, after.keySlides.merged)
        assertEquals(KeySlide.STROKE, after.keySlides.t9)
        // 英文滑行开着，中文 26 键的角标照样是滑动（12-13 前被英文滑行整个锁成长按）。
        assertFalse(after.forSlideKeyboard(SlideKeyboard.CHINESE_LETTERS).cornersOnLongPress)
        // 这个键盘没有的选项不收。
        assertEquals(after, after.withKeySlide(SlideKeyboard.OTHER_LETTERS, KeySlide.STROKE))
    }

    @Test fun upgradeKeepsWhatEachKeyboardDidIn11611() {
        assertEquals(KeySlides(), KeySlides.migrate(flags, cornerOn = true))
        // 14 键默认左右选字母开着，笔画辅助在 14 键上 1.16.11 从来没生效（GitHub 1044）：升级后 14 键仍是选字母。
        val stroke = KeySlides.migrate(flags.copy(stroke = true), cornerOn = true)
        assertEquals(KeySlide.KEY_LETTERS, stroke.merged)
        assertEquals(KeySlide.STROKE, stroke.chineseLetters)
        assertEquals(KeySlide.STROKE, stroke.t9)
        assertEquals(KeySlide.CORNER, stroke.otherLetters)
        // 九键拂动开着时九键的笔画滑动被拂动吃掉了：升级后九键仍是拂动。
        assertEquals(KeySlide.KEY_LETTERS, KeySlides.migrate(flags.copy(stroke = true, t9Flick = true), true).t9)
        // 整个键盘移光标 1.16.11 压过所有滑动。
        val cursor = KeySlides.migrate(flags.copy(cursor = true, englishGlide = true), true)
        assertTrue(SlideKeyboard.entries.all { cursor[it] == KeySlide.CURSOR })
        // 英文滑行只管英文键盘。
        assertEquals(KeySlides(otherLetters = KeySlide.GLIDE), KeySlides.migrate(flags.copy(englishGlide = true), true))
        assertEquals(KeySlide.OFF, KeySlides.migrate(flags.copy(mergedLetters = false), cornerOn = false).merged)
    }

    @Test fun oldSwitchWrittenElsewhereIsFoldedBack() {
        val stored = KeySlides(chineseLetters = KeySlide.HANDWRITING, merged = KeySlide.HANDWRITING)
        val written = stored.legacy()
        // 工具栏只把中文滑行写成开：只有中文字母键盘换成滑行，合并键的手写不动。
        val glide = KeySlides.reconcile(stored, written.copy(chineseGlide = true), cornerOn = true)
        assertEquals(KeySlide.GLIDE, glide.chineseLetters)
        assertEquals(KeySlide.HANDWRITING, glide.merged)
        // 关掉键盘手写：用它的键盘回到角标。
        val off = KeySlides.reconcile(stored, written.copy(handwriting = false), cornerOn = true)
        assertEquals(KeySlide.CORNER, off.chineseLetters)
        assertEquals(KeySlide.CORNER, off.merged)
        assertEquals(stored, KeySlides.reconcile(stored, written, true))
    }

    @Test fun legacySwitchesFollowTheChoicesAndSettle() {
        val prefs = KeyboardInputPreferences(keySlides = KeySlides(t9 = KeySlide.KEY_LETTERS, merged = KeySlide.STROKE))
            .withLegacyFromSlides()
        assertTrue(prefs.t9FlickLetters)
        assertTrue(prefs.strokeAssistSlide)
        assertFalse(prefs.fourteenLetterSwipe)
        assertEquals(prefs, prefs.withLegacyFromSlides())
        assertEquals(prefs.keySlides, KeySlides.reconcile(prefs.keySlides, prefs.legacySlideFlags, prefs.cornerSymbolInput))
    }

    @Test fun spaceHoldCursorSurvivesAKeyboardChoosingCursor() {
        val space = KeyboardInputPreferences(spaceHold = SpaceHoldAction.CURSOR, cursorGesture = CursorGestureMode.SPACE)
        val t9Cursor = space.withKeySlide(SlideKeyboard.T9, KeySlide.CURSOR)
        assertEquals(CursorGestureMode.KEYBOARD, t9Cursor.cursorGesture)
        // 别的键盘照旧长按空格移光标。
        assertEquals(CursorGestureMode.SPACE, t9Cursor.forSlideKeyboard(SlideKeyboard.CHINESE_LETTERS).cursorGesture)
        assertEquals(CursorGestureMode.KEYBOARD, t9Cursor.forSlideKeyboard(SlideKeyboard.T9).cursorGesture)
        // 九键不再移光标：回到长按空格移光标。
        assertEquals(CursorGestureMode.SPACE, t9Cursor.withKeySlide(SlideKeyboard.T9, KeySlide.CORNER).cursorGesture)
    }

    @Test fun singleSwitchTogglesOnlyItsKeyboard() {
        val base = KeyboardInputPreferences(keySlides = KeySlides(merged = KeySlide.HANDWRITING)).withLegacyFromSlides()
        val on = base.toggleKeySlide(SlideKeyboard.MERGED, KeySlide.STROKE, true)
        assertEquals(KeySlide.STROKE, on.keySlides.merged)
        assertEquals(KeySlide.CORNER, on.keySlides.chineseLetters)
        // 关：合并键退回选字母，其余退回角标；正在用别的就不动。
        assertEquals(KeySlide.KEY_LETTERS, on.toggleKeySlide(SlideKeyboard.MERGED, KeySlide.STROKE, false).keySlides.merged)
        assertEquals(on, on.toggleKeySlide(SlideKeyboard.T9, KeySlide.GLIDE, false))
        assertEquals(KeySlide.OFF, base.copy(cornerSymbolInput = false).withKeySlide(SlideKeyboard.T9, KeySlide.GLIDE)
            .toggleKeySlide(SlideKeyboard.T9, KeySlide.GLIDE, false).keySlides.t9)
    }

    /**
     * 「上下滑输入符号」关着的老用户升级：各键盘迁成「关」，键盘上那一份不能把角标改成长按，否则打字键算作滑动被接管，
     * 「滑到哪个键就按哪个键」（他 11-14）和字母上自设的上下滑动作都没了（KeyButton 的 slideTaps / nonCornerSlide）。
     * 这里守的是 slideTaps 读的偏好那几项：没有角标滑动、不是长按角标、没有别的滑动、整个键盘不移光标。
     */
    @Test fun upgradeWithCornersOffKeepsSlideToAnotherKey() {
        val legacy = flags.copy(mergedLetters = false)
        val prefs = KeyboardInputPreferences(cornerSymbolInput = false,
            keySlides = KeySlides.migrate(legacy, cornerOn = false)).withLegacyFromSlides()
        for (kb in SlideKeyboard.entries) {
            assertEquals("$kb 迁成关", KeySlide.OFF, prefs.keySlides[kb])
            val view = prefs.forSlideKeyboard(kb)
            assertFalse("$kb 不能把角标改成长按", view.cornersOnLongPress)
            assertFalse("$kb 没有角标滑动", view.cornerSwipeActive)
            assertFalse(view.glideTyping || view.chineseGlideTyping || view.t9GlideTyping || view.t9FlickLetters ||
                view.fourteenLetterSwipe || view.strokeAssistSlide || view.keyboardHandwriting)
            assertTrue(view.cursorGesture != CursorGestureMode.KEYBOARD)
        }
        // 角标开着却选了「关」：角标照旧改长按（键上滑动不做事）。
        val cornersOn = KeyboardInputPreferences(keySlides = KeySlides(t9 = KeySlide.OFF)).withLegacyFromSlides()
        assertTrue(cornersOn.forSlideKeyboard(SlideKeyboard.T9).cornersOnLongPress)
    }
}
