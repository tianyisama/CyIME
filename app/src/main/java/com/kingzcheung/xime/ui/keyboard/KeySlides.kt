package com.kingzcheung.xime.ui.keyboard

import com.kingzcheung.xime.settings.InputLanguage
import com.kingzcheung.xime.settings.InputProfile
import com.kingzcheung.xime.settings.LayoutTraits
import com.kingzcheung.xime.settings.TapCode

/**
 * 键上滑动按键盘选（他 12-08「我的键盘滑动只能有一种功能」；12-13「五选一思路没问题，但不同语言、不同键盘被一起锁住是 bug」）：
 * 每一类键盘各有一个选择，这个键盘的字母/数字键滑动就只做这一件事，空闲和打拼音时都一样；别的键盘不受影响，没有任何锁。
 *
 * 键盘按「键上长什么」分（[SlideKeyboard.of]，从 [LayoutTraits] 推，不看布局名字）：新建布局自动归到其中一类。
 * 注音、假名九键、笔画键盘、手写板、数字和符号页不在这里：它们没有这个选择，滑行、笔画筛选、键盘手写永远不会出现在上面。
 *
 * 存法：每类键盘一个字符串（[SlideKeyboard.prefKey]）。旧开关（glide_typing_v2、glide_typing_chinese、t9_glide_typing、
 * t9_flick_letters、fourteen_letter_swipe、stroke_assist_slide、keyboard_handwriting、cursor_gesture_mode=KEYBOARD）
 * 只用来升级和恢复旧备份：save() 只删不写（12-14 查重复，以前跟着再存一份，每次读写来回换算）。
 * 存储里读到旧键（旧备份、旧版本写的），读的时候按「新打开的那个说了算」换算进来一次（[reconcile]），下次 save() 删掉。
 * 程序里改键上滑动只走 [withKeySlide] / [toggleKeySlide]。
 */
/** [short]：设置页分段按钮里的字（六格放得下）。 */
enum class KeySlide(val label: String, val short: String) {
    /** 上下滑出键上的上下角标（角标方式「滑动 / 滑动+气泡 / 长按」照旧在角标那组选）。 */
    CORNER("角标", "角标"),
    /** 合并键：左右滑出左右字母、上下滑出角标；九键：上下左右滑出字母（原「拂动」）。 */
    KEY_LETTERS("滑出键上的字", "选字母"),
    GLIDE("滑行", "滑行"),
    /** 打拼音时在键上划横竖撇点折筛字；空闲时滑动不做事。 */
    STROKE("笔画筛选", "笔画"),
    HANDWRITING("键盘手写", "手写"),
    /** 在键盘上左右滑移光标（原「键盘面板滑动光标」），按住 Shift 滑是选中。 */
    CURSOR("移动光标", "光标"),
    OFF("关", "关");

    companion object {
        fun fromName(name: String?): KeySlide? = entries.firstOrNull { it.name == name }
    }
}

enum class SlideKeyboard(val title: String, val prefKey: String, val options: List<KeySlide>) {
    CHINESE_LETTERS("中文字母键盘（26 键、自建单字母）", "key_slide_chinese_letters",
        listOf(KeySlide.CORNER, KeySlide.GLIDE, KeySlide.STROKE, KeySlide.HANDWRITING, KeySlide.CURSOR, KeySlide.OFF)),
    MERGED("合并键键盘（14 键、17/18 键、自建十八键）", "key_slide_merged",
        listOf(KeySlide.KEY_LETTERS, KeySlide.CORNER, KeySlide.STROKE, KeySlide.HANDWRITING, KeySlide.CURSOR, KeySlide.OFF)),
    T9("中文九键", "key_slide_t9",
        listOf(KeySlide.CORNER, KeySlide.KEY_LETTERS, KeySlide.GLIDE, KeySlide.STROKE, KeySlide.CURSOR, KeySlide.OFF)),
    OTHER_LETTERS("英文及其他语言字母键盘", "key_slide_other_letters",
        listOf(KeySlide.CORNER, KeySlide.GLIDE, KeySlide.CURSOR, KeySlide.OFF));

    /** 这个键盘上选这一项，滑动具体做什么（设置页每个选项下面的一行）。 */
    fun describe(slide: KeySlide): String = when (slide) {
        KeySlide.CORNER -> "上下滑出键上的上下角标"
        KeySlide.KEY_LETTERS -> if (this == T9) "上下左右滑出键上的字母，长按出数字" else "左右滑出左右两个字母，上下滑出角标"
        KeySlide.GLIDE -> when (this) {
            T9 -> "一笔划过几个数字键出词（九键滑行），长按出数字"
            OTHER_LETTERS -> "一笔划过字母出英文单词"
            else -> "一笔划过字母出词"
        }
        KeySlide.STROKE -> "打拼音时在键上划横竖撇点折筛候选字；没在打字时滑动不做事"
        KeySlide.HANDWRITING -> "在键上直接写字，点按照常打字母；正在打拼音时先上屏或删掉再写"
        KeySlide.CURSOR -> "在键盘上左右滑移光标，按住 Shift 滑是选中"
        KeySlide.OFF -> "键上滑动不做事"
    } + if (slide == KeySlide.CORNER || slide == KeySlide.KEY_LETTERS && this == MERGED) "" else "；角标改为长按弹出"

    companion object {
        /**
         * 屏幕上这一刻显示的是哪类键盘：只有字母主键盘和九键算；数字、符号页、笔画键盘、注音、假名、手写板返回 null。
         * [mainLetterPage] 是不是字母/九键主键盘页（不是数字页、符号页）。
         */
        fun of(profile: InputProfile, asciiMode: Boolean, mainLetterPage: Boolean): SlideKeyboard? =
            of(profile.language, asciiMode, mainLetterPage, LayoutTraits.of(profile.layout))

        fun of(language: InputLanguage, asciiMode: Boolean, mainLetterPage: Boolean, traits: LayoutTraits): SlideKeyboard? {
            if (!mainLetterPage) return null
            if (asciiMode || language != InputLanguage.CHINESE) {
                return if (traits.letterKeys || asciiMode) OTHER_LETTERS else null
            }
            return when {
                traits.tap == TapCode.DIGIT -> T9
                traits.mergedKeys -> MERGED
                traits.letterKeys -> CHINESE_LETTERS
                else -> null
            }
        }
    }
}

/** 四类键盘各自的选择。 */
data class KeySlides(
    val chineseLetters: KeySlide = KeySlide.CORNER,
    val merged: KeySlide = KeySlide.KEY_LETTERS,
    val t9: KeySlide = KeySlide.CORNER,
    val otherLetters: KeySlide = KeySlide.CORNER,
) {
    operator fun get(keyboard: SlideKeyboard): KeySlide = when (keyboard) {
        SlideKeyboard.CHINESE_LETTERS -> chineseLetters
        SlideKeyboard.MERGED -> merged
        SlideKeyboard.T9 -> t9
        SlideKeyboard.OTHER_LETTERS -> otherLetters
    }

    /** 选一项只改这个键盘；这个键盘没有的选项不收。 */
    fun with(keyboard: SlideKeyboard, slide: KeySlide): KeySlides {
        if (slide !in keyboard.options) return this
        return when (keyboard) {
            SlideKeyboard.CHINESE_LETTERS -> copy(chineseLetters = slide)
            SlideKeyboard.MERGED -> copy(merged = slide)
            SlideKeyboard.T9 -> copy(t9 = slide)
            SlideKeyboard.OTHER_LETTERS -> copy(otherLetters = slide)
        }
    }

    fun any(slide: KeySlide): Boolean = SlideKeyboard.entries.any { this[it] == slide }

    /** 按这些选择算出来的旧开关（设置页读「任一键盘开着」、和存储里的旧键比对时用）。 */
    fun legacy(): LegacySlideFlags = LegacySlideFlags(
        englishGlide = otherLetters == KeySlide.GLIDE,
        chineseGlide = chineseLetters == KeySlide.GLIDE,
        t9Glide = t9 == KeySlide.GLIDE,
        t9Flick = t9 == KeySlide.KEY_LETTERS,
        mergedLetters = merged == KeySlide.KEY_LETTERS,
        stroke = any(KeySlide.STROKE),
        handwriting = any(KeySlide.HANDWRITING),
        cursor = any(KeySlide.CURSOR),
    )

    companion object {
        /**
         * 没存过（1.16.11 及以前升上来）：每个键盘取 1.16.11 在它上面实际起作用的那一种，升级后手感不变。
         * 1.16.11 的先后：整个键盘移光标 > 滑行 > 键盘手写 > 拂动/左右选字母 > 笔画辅助 > 角标。
         */
        fun migrate(flags: LegacySlideFlags, cornerOn: Boolean): KeySlides {
            val rest = if (cornerOn) KeySlide.CORNER else KeySlide.OFF
            fun pick(vararg candidates: Pair<Boolean, KeySlide>): KeySlide = candidates.firstOrNull { it.first }?.second ?: rest
            return KeySlides(
                chineseLetters = pick(flags.cursor to KeySlide.CURSOR, flags.chineseGlide to KeySlide.GLIDE,
                    flags.handwriting to KeySlide.HANDWRITING, flags.stroke to KeySlide.STROKE),
                merged = pick(flags.cursor to KeySlide.CURSOR, flags.mergedLetters to KeySlide.KEY_LETTERS,
                    flags.stroke to KeySlide.STROKE),
                t9 = pick(flags.cursor to KeySlide.CURSOR, flags.t9Glide to KeySlide.GLIDE,
                    flags.t9Flick to KeySlide.KEY_LETTERS, flags.stroke to KeySlide.STROKE),
                otherLetters = pick(flags.cursor to KeySlide.CURSOR, flags.englishGlide to KeySlide.GLIDE),
            )
        }

        /**
         * 存着的选择和旧键对不上：说明有地方只改了旧键（工具栏快捷开关、新手页、备份恢复、旧版本）。
         * 新打开的那个说了算，只改它能管到的键盘；某个键盘正在用的功能被关掉，这个键盘回到角标（角标关着就是「关」）。
         */
        fun reconcile(stored: KeySlides, flags: LegacySlideFlags, cornerOn: Boolean): KeySlides {
            val written = stored.legacy()
            if (written == flags) return stored
            val rest = if (cornerOn) KeySlide.CORNER else KeySlide.OFF
            var next = stored
            fun turnedOn(now: Boolean, before: Boolean) = now && !before
            fun turnedOff(now: Boolean, before: Boolean) = !now && before
            // 关掉的先处理：正在用它的键盘回到角标。
            SlideKeyboard.entries.forEach { kb ->
                val off = when (next[kb]) {
                    KeySlide.GLIDE -> when (kb) {
                        SlideKeyboard.CHINESE_LETTERS -> turnedOff(flags.chineseGlide, written.chineseGlide)
                        SlideKeyboard.T9 -> turnedOff(flags.t9Glide, written.t9Glide)
                        SlideKeyboard.OTHER_LETTERS -> turnedOff(flags.englishGlide, written.englishGlide)
                        SlideKeyboard.MERGED -> false
                    }
                    KeySlide.KEY_LETTERS -> when (kb) {
                        SlideKeyboard.MERGED -> turnedOff(flags.mergedLetters, written.mergedLetters)
                        SlideKeyboard.T9 -> turnedOff(flags.t9Flick, written.t9Flick)
                        else -> false
                    }
                    KeySlide.STROKE -> turnedOff(flags.stroke, written.stroke)
                    KeySlide.HANDWRITING -> turnedOff(flags.handwriting, written.handwriting)
                    KeySlide.CURSOR -> turnedOff(flags.cursor, written.cursor)
                    else -> false
                }
                if (off) next = next.with(kb, rest)
            }
            // 新打开的：只给能做这件事的键盘。
            if (turnedOn(flags.chineseGlide, written.chineseGlide)) next = next.with(SlideKeyboard.CHINESE_LETTERS, KeySlide.GLIDE)
            if (turnedOn(flags.englishGlide, written.englishGlide)) next = next.with(SlideKeyboard.OTHER_LETTERS, KeySlide.GLIDE)
            if (turnedOn(flags.t9Glide, written.t9Glide)) next = next.with(SlideKeyboard.T9, KeySlide.GLIDE)
            if (turnedOn(flags.t9Flick, written.t9Flick)) next = next.with(SlideKeyboard.T9, KeySlide.KEY_LETTERS)
            if (turnedOn(flags.mergedLetters, written.mergedLetters)) next = next.with(SlideKeyboard.MERGED, KeySlide.KEY_LETTERS)
            if (turnedOn(flags.handwriting, written.handwriting)) {
                next = next.with(SlideKeyboard.CHINESE_LETTERS, KeySlide.HANDWRITING).with(SlideKeyboard.MERGED, KeySlide.HANDWRITING)
            }
            if (turnedOn(flags.stroke, written.stroke)) {
                listOf(SlideKeyboard.CHINESE_LETTERS, SlideKeyboard.MERGED, SlideKeyboard.T9).forEach { next = next.with(it, KeySlide.STROKE) }
            }
            if (turnedOn(flags.cursor, written.cursor)) SlideKeyboard.entries.forEach { next = next.with(it, KeySlide.CURSOR) }
            return next
        }
    }
}

/** 旧开关里和键上滑动有关的那几个（「任一键盘开着」的意思）。 */
data class LegacySlideFlags(
    val englishGlide: Boolean,
    val chineseGlide: Boolean,
    val t9Glide: Boolean,
    val t9Flick: Boolean,
    val mergedLetters: Boolean,
    val stroke: Boolean,
    val handwriting: Boolean,
    val cursor: Boolean,
)

internal val KeyboardInputPreferences.legacySlideFlags: LegacySlideFlags get() = LegacySlideFlags(
    englishGlide = glideTyping,
    chineseGlide = chineseGlideTyping,
    t9Glide = t9GlideTyping,
    t9Flick = t9FlickLetters,
    mergedLetters = fourteenLetterSwipe,
    stroke = strokeAssistSlide,
    handwriting = keyboardHandwriting,
    cursor = cursorGesture == CursorGestureMode.KEYBOARD,
)

/** 把旧开关写成和 [KeyboardInputPreferences.keySlides] 一致（存盘、设置页读「任一键盘开着」时用）。 */
internal fun KeyboardInputPreferences.withLegacyFromSlides(): KeyboardInputPreferences {
    val l = keySlides.legacy()
    // 长按空格移光标（cursorGesture=SPACE）和某个键盘选「移动光标」（KEYBOARD）共用一个枚举：转成 KEYBOARD 时把空格那一项记在
    // spaceHold 里，没选移动光标的键盘照旧长按空格移光标（[forSlideKeyboard] 的 keepCursorSpace）。
    val hold = if (l.cursor && cursorGesture == CursorGestureMode.SPACE) SpaceHoldAction.CURSOR else spaceHold
    return copy(
        spaceHold = hold,
        glideTyping = l.englishGlide,
        chineseGlideTyping = l.chineseGlide,
        t9GlideTyping = l.t9Glide,
        t9FlickLetters = l.t9Flick,
        fourteenLetterSwipe = l.mergedLetters,
        strokeAssistSlide = l.stroke,
        keyboardHandwriting = l.handwriting,
        cursorGesture = when {
            l.cursor -> CursorGestureMode.KEYBOARD
            cursorGesture == CursorGestureMode.KEYBOARD -> if (hold == SpaceHoldAction.CURSOR) CursorGestureMode.SPACE else CursorGestureMode.NONE
            else -> cursorGesture
        },
        keySlideMode = null,
    )
}

/** 设置页：给某类键盘选一项，旧开关跟着写好。 */
fun KeyboardInputPreferences.withKeySlide(keyboard: SlideKeyboard, slide: KeySlide): KeyboardInputPreferences =
    copy(keySlides = keySlides.with(keyboard, slide)).withLegacyFromSlides()

/**
 * 设置页里旧式的单项开关（「九键拂动」「中文滑行」……）：开 = 这个键盘选它；关 = 这个键盘正在用它时退回默认
 * （合并键退回「滑出键上的字」，其余退回角标，角标关着就是「关」）。只改 [keyboard] 这一类。
 */
fun KeyboardInputPreferences.toggleKeySlide(keyboard: SlideKeyboard, slide: KeySlide, on: Boolean): KeyboardInputPreferences = when {
    on -> withKeySlide(keyboard, slide)
    keySlides[keyboard] != slide -> this
    keyboard == SlideKeyboard.MERGED && slide != KeySlide.KEY_LETTERS -> withKeySlide(keyboard, KeySlide.KEY_LETTERS)
    else -> withKeySlide(keyboard, if (cornerSymbolInput) KeySlide.CORNER else KeySlide.OFF)
}

/**
 * 键盘上用的那一份：只留 [keyboard] 这类键盘选的那一种，其余滑动开关全关；不是 [KeySlide.CORNER]（合并键的「滑出键上的字」也算角标在）
 * 时角标改为长按弹出（[KeyboardInputPreferences.cornersOnLongPress]）。null（数字、符号页、注音、假名……）时所有键上滑动功能都关，
 * 角标照存着的方式。按键代码只读这一份，所以一个键盘上同一时间只会有一种滑动，换键盘自动换规则，键盘之间不会互相锁。
 */
fun KeyboardInputPreferences.forSlideKeyboard(keyboard: SlideKeyboard?): KeyboardInputPreferences {
    val slide = keyboard?.let { keySlides[it] }
    val keepCursorSpace = if (cursorGesture == CursorGestureMode.KEYBOARD)
        (if (spaceHold == SpaceHoldAction.CURSOR) CursorGestureMode.SPACE else CursorGestureMode.NONE) else cursorGesture
    // 「关」而角标也关着（「上下滑输入符号」关的老用户升级后各键盘迁成「关」，KeySlides.migrate）：没有角标要挪去长按。
    // 当成长按会把打字键算作滑动被接管（KeyButton 的 nonCornerSlide）：「滑到哪个键就按哪个键」（他 11-14）没了，
    // 给字母设的上下滑动作（撤销、复制）也被收进长按，和 1.16.11 不一样（12-15 设置页线程查出，ceb9c64 起）。
    val cornerOwns = slide == null || slide == KeySlide.CORNER || slide == KeySlide.KEY_LETTERS && keyboard == SlideKeyboard.MERGED ||
        slide == KeySlide.OFF && !cornerSymbolInput
    return copy(
        glideTyping = slide == KeySlide.GLIDE && keyboard == SlideKeyboard.OTHER_LETTERS,
        chineseGlideTyping = slide == KeySlide.GLIDE && keyboard == SlideKeyboard.CHINESE_LETTERS,
        t9GlideTyping = slide == KeySlide.GLIDE && keyboard == SlideKeyboard.T9,
        t9FlickLetters = slide == KeySlide.KEY_LETTERS && keyboard == SlideKeyboard.T9,
        fourteenLetterSwipe = slide == KeySlide.KEY_LETTERS && keyboard == SlideKeyboard.MERGED,
        strokeAssistSlide = slide == KeySlide.STROKE,
        keyboardHandwriting = slide == KeySlide.HANDWRITING,
        cursorGesture = if (slide == KeySlide.CURSOR) CursorGestureMode.KEYBOARD else keepCursorSpace,
        cornersOnLongPress = !cornerOwns,
        keySlideMode = null,
    )
}
