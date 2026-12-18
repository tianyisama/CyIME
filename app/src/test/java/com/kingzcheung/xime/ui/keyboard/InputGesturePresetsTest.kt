package com.kingzcheung.xime.ui.keyboard

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 用户 11-01「脱裤子放屁的设置项」：互锁的几对开关在设置页合成一个选择，存的值不变。
 * 这里检查旧值组合换算成的选项和键盘实际效果一致，选了以后写回的值也和以前一样。
 */
class InputGesturePresetsTest {
    private val base = KeyboardInputPreferences(cursorGesture = CursorGestureMode.SPACE)

    @Test fun `corner input choice reads old values the way the keyboard behaves`() {
        assertEquals(CornerInputChoice.SWIPE, CornerInputChoice.of(base))
        assertEquals(CornerInputChoice.SWIPE_BUBBLE, CornerInputChoice.of(base.copy(letterLongPressMenu = true)))
        assertEquals(CornerInputChoice.LONG_PRESS, CornerInputChoice.of(base.copy(symbolInputMode = SymbolInputMode.LONG_PRESS)))
        // 加锁以前两个都开着：长按总是出角标、气泡出不来，按实际效果算「长按输入」。
        assertEquals(CornerInputChoice.LONG_PRESS, CornerInputChoice.of(
            base.copy(symbolInputMode = SymbolInputMode.LONG_PRESS, letterLongPressMenu = true)))
    }

    @Test fun `every corner input choice is recognised after applying it and keeps unrelated settings`() {
        for (start in listOf(base, base.copy(reverseSymbolSwipe = true, keyTextScale = 1.3f, letterLongPressMenu = true))) {
            for (choice in CornerInputChoice.entries) {
                val applied = choice.applyTo(start)
                assertEquals(choice, CornerInputChoice.of(applied))
                assertEquals(start.reverseSymbolSwipe, applied.reverseSymbolSwipe)
                assertEquals(start.keyTextScale, applied.keyTextScale, 0f)
            }
        }
        val swipe = CornerInputChoice.SWIPE.applyTo(base)
        assertEquals(SymbolInputMode.SWIPE_UP, swipe.symbolInputMode)
        assertFalse(swipe.letterLongPressMenu)
        val bubble = CornerInputChoice.SWIPE_BUBBLE.applyTo(base)
        assertEquals(SymbolInputMode.SWIPE_UP, bubble.symbolInputMode)
        assertTrue(bubble.letterLongPressMenu)
        // 选长按：字母气泡关掉（长按被角标占了）；不再顺带打开九键拂动，九键滑动是九键自己那一行的选择（12-13）。
        val longPress = CornerInputChoice.LONG_PRESS.applyTo(base.copy(letterLongPressMenu = true))
        assertEquals(SymbolInputMode.LONG_PRESS, longPress.symbolInputMode)
        assertFalse(longPress.t9FlickLetters)
        assertFalse(longPress.letterLongPressMenu)
    }

    @Test fun `key label case choice maps the two old switches`() {
        assertEquals(KeyLabelCaseChoice.LOWER, KeyLabelCaseChoice.of(base))
        assertEquals(KeyLabelCaseChoice.UPPER, KeyLabelCaseChoice.of(base.copy(uppercaseKeyLabels = true)))
        assertEquals(KeyLabelCaseChoice.CHINESE_UPPER, KeyLabelCaseChoice.of(base.copy(chineseUppercaseKeyLabels = true)))
        // 加锁以前两个都开着：键盘按「一律大写」画（QwertyRowOptions）。
        assertEquals(KeyLabelCaseChoice.UPPER, KeyLabelCaseChoice.of(
            base.copy(uppercaseKeyLabels = true, chineseUppercaseKeyLabels = true)))
        for (choice in KeyLabelCaseChoice.entries) {
            val applied = choice.applyTo(base.copy(uppercaseKeyLabels = true, chineseUppercaseKeyLabels = true))
            assertEquals(choice, KeyLabelCaseChoice.of(applied))
            assertFalse("$choice writes at most one", applied.uppercaseKeyLabels && applied.chineseUppercaseKeyLabels)
        }
    }

    @Test fun `space hold and keyboard swipe cursor no longer switch each other off`() {
        // 原「滑动移动光标：长按空格」= 长按空格三选一的「移动光标」。
        assertEquals(SpaceHoldAction.CURSOR, CursorChoices.spaceHold(base))
        assertFalse(CursorChoices.keyboardSwipe(base))
        // 12-13：键盘滑动移光标是每个键盘「键上滑动」的一项；某个键盘选了它，长按空格照样移光标（记在 spaceHold）。
        val t9Cursor = base.withKeySlide(SlideKeyboard.T9, KeySlide.CURSOR)
        assertTrue(CursorChoices.keyboardSwipe(t9Cursor))
        assertEquals(CursorGestureMode.KEYBOARD, t9Cursor.cursorGesture)
        assertEquals(SpaceHoldAction.CURSOR, CursorChoices.spaceHold(t9Cursor))
        // 长按空格换成语音：不碰九键的选择。
        val voice = CursorChoices.withSpaceHold(t9Cursor, SpaceHoldAction.VOICE_TOGGLE)
        assertEquals(SpaceHoldAction.VOICE_TOGGLE, CursorChoices.spaceHold(voice))
        assertEquals(KeySlide.CURSOR, voice.keySlides.t9)
        // 从「移动光标」换成连续空格：不再顺带打开整个键盘移光标（那会占掉所有键盘的滑动）。
        val repeat = CursorChoices.withSpaceHold(base, SpaceHoldAction.REPEAT)
        assertEquals(SpaceHoldAction.REPEAT, CursorChoices.spaceHold(repeat))
        assertEquals(CursorGestureMode.NONE, repeat.cursorGesture)
        // 总开关：开 = 每个键盘都选移动光标；关 = 用它的键盘退回默认，长按空格的选择不动。
        val all = CursorChoices.withKeyboardSwipe(repeat, true)
        assertTrue(SlideKeyboard.entries.all { all.keySlides[it] == KeySlide.CURSOR })
        val none = CursorChoices.withKeyboardSwipe(all, false)
        assertEquals(KeySlides(), none.keySlides)
        assertEquals(SpaceHoldAction.REPEAT, CursorChoices.spaceHold(none))
        assertNull(CursorChoices.keyboardSwipeLock(base.copy(glideTyping = true)))
    }

    /** 合成一个选择的几对不再产生锁；剩下的锁照旧。 */
    @Test fun `merged pairs no longer lock each other, the remaining locks still do`() {
        val everything = base.copy(symbolInputMode = SymbolInputMode.LONG_PRESS, letterLongPressMenu = true,
            doublePinyinKeyHints = true, uppercaseKeyLabels = true, chineseUppercaseKeyLabels = true)
        val merged = setOf(InputGestureLock.Option.SYMBOL_INPUT_MODE, InputGestureLock.Option.LETTER_LONG_PRESS_MENU,
            InputGestureLock.Option.DOUBLE_PINYIN_KEY_HINTS, InputGestureLock.Option.CORNER_HINTS,
            InputGestureLock.Option.UPPERCASE_KEY_LABELS, InputGestureLock.Option.CHINESE_UPPERCASE_KEY_LABELS)
        for (settings in listOf(base, everything)) {
            assertTrue(InputGestureLocks.of(settings).none { it.option in merged })
        }
        // 12-13：滑行、拂动、笔画、手写、键盘移光标、角标之间不再有任何锁（每个键盘各选一种，见 KeySlidesTest）。
        val slides = base.copy(glideTyping = true, chineseGlideTyping = true, t9GlideTyping = true, t9FlickLetters = true,
            strokeAssistSlide = true, keyboardHandwriting = true, cursorGesture = CursorGestureMode.KEYBOARD)
        for (settings in listOf(slides, everything)) {
            assertTrue(InputGestureLocks.of(settings).none { it.option in setOf(InputGestureLock.Option.CURSOR_GESTURE,
                InputGestureLock.Option.GLIDE_TYPING, InputGestureLock.Option.T9_FLICK_LETTERS,
                InputGestureLock.Option.SYMBOL_INPUT_MODE, InputGestureLock.Option.KEYBOARD_HANDWRITING) })
        }
        // Shift：先开的锁住另一个。
        assertEquals("已被「ing 放在 Shift 键上」锁定", InputGestureLocks.lockFor(base.copy(doublePinyinSemicolonOnShift = true),
            InputGestureLock.Option.SHIFT_SYLLABLE_SPLIT, true)?.message)
        assertEquals("已被「Shift 键分词」锁定", InputGestureLocks.lockFor(base.copy(shiftSyllableSplit = true),
            InputGestureLock.Option.SEMICOLON_ON_SHIFT, true)?.message)
        assertNull(InputGestureLocks.lockFor(base, InputGestureLock.Option.SHIFT_SYLLABLE_SPLIT, true))
        assertNull(InputGestureLocks.lockFor(base, InputGestureLock.Option.SEMICOLON_ON_SHIFT, true))
        // 12-08：「辅」已统一移到候选栏，不再占 26/14 键 Shift 或九键「符」，因此九键/26 键辅助码与 Shift 键分词互不加锁。
        assertNull(InputGestureLocks.lockFor(base.copy(auxCodeEnabled = true),
            InputGestureLock.Option.SHIFT_SYLLABLE_SPLIT, true))
        assertNull(InputGestureLocks.lockFor(base.copy(shiftSyllableSplit = true),
            InputGestureLock.Option.DOUBLE_PINYIN_AUX_CODE, true))
        assertNull(InputGestureLocks.lockFor(base, InputGestureLock.Option.DOUBLE_PINYIN_AUX_CODE, true))
    }

    @Test fun `corner style is its own choice and never forced by a slide`() {
        // 12-13：开着滑行、拂动、笔画时，角标方式不再被锁成「长按输入」；没选角标的那个键盘自己改长按（forSlideKeyboard）。
        for (settings in listOf(base.copy(glideTyping = true), base.copy(chineseGlideTyping = true), base.copy(t9GlideTyping = true),
            base.copy(t9FlickLetters = true, strokeAssistSlide = true))) {
            assertEquals(CornerInputChoice.SWIPE, CornerInputChoice.of(settings))
            assertNull(InputGestureLocks.glideCornerLock(settings))
        }
        assertEquals(CornerInputChoice.SWIPE_BUBBLE, CornerInputChoice.of(CornerInputChoice.SWIPE_BUBBLE.applyTo(base)))
    }

    @Test fun `choosing long press corners leaves nine key slide alone`() {
        assertEquals(base.t9FlickLetters, InputGestureLocks.withSymbolInputMode(base, SymbolInputMode.LONG_PRESS).t9FlickLetters)
        assertEquals(SymbolInputMode.LONG_PRESS, InputGestureLocks.withSymbolInputMode(base, SymbolInputMode.LONG_PRESS).symbolInputMode)
    }

    @Test fun `keyboard top style reads the two old switches the way the keyboard draws`() {
        assertEquals(KeyboardTopStyle.ROUNDED, KeyboardTopStyle.of(roundedTop = true, softTopEdge = false, glass = true))
        // 圆角开着时柔化本来就不生效（圆角缺口里没法渐变）。
        assertEquals(KeyboardTopStyle.ROUNDED, KeyboardTopStyle.of(roundedTop = true, softTopEdge = true, glass = true))
        assertEquals(KeyboardTopStyle.SOFT, KeyboardTopStyle.of(roundedTop = false, softTopEdge = true, glass = true))
        // 没开玻璃时柔化不起作用，看到的是直角。
        assertEquals(KeyboardTopStyle.SQUARE, KeyboardTopStyle.of(roundedTop = false, softTopEdge = true, glass = false))
        assertEquals(KeyboardTopStyle.SQUARE, KeyboardTopStyle.of(roundedTop = false, softTopEdge = false, glass = true))
        for (style in KeyboardTopStyle.entries) {
            assertEquals(style, KeyboardTopStyle.of(style.roundedTop, style.softTopEdge, glass = true))
        }
    }
}
