package com.kingzcheung.xime.service

import android.view.KeyEvent
import com.kingzcheung.xime.rime.AuxCodeSession
import com.kingzcheung.xime.rime.AuxCodeTables
import com.kingzcheung.xime.rime.RimeProcessResult
import com.kingzcheung.xime.rime.merged14Groups
import com.kingzcheung.xime.settings.CustomKeyboardLayouts
import com.kingzcheung.xime.settings.DoublePinyinSchemes
import com.kingzcheung.xime.settings.EngineProfile
import com.kingzcheung.xime.settings.InputLanguage
import com.kingzcheung.xime.settings.InputLayout
import com.kingzcheung.xime.settings.InputMode
import com.kingzcheung.xime.settings.InputProfile
import com.kingzcheung.xime.settings.InputScheme
import com.kingzcheung.xime.settings.LayoutKind
import com.kingzcheung.xime.settings.SettingsPreferences
import com.kingzcheung.xime.settings.SpellingPatches
import java.util.concurrent.FutureTask

/** 只有本机键位表生成的双拼才解释尾码。导入方案即使声明双拼，也由自己的拼写规则处理。 */
internal data class DirectAuxLayout(val shape: String, val pairs: List<String>, val fourteen: Boolean) {
    companion object {
        fun resolve(profile: InputProfile, shape: String?): DirectAuxLayout? {
            if (shape == null || profile.language != InputLanguage.CHINESE || profile.mode != InputMode.KEYBOARD ||
                profile.scheme != InputScheme.DOUBLE_PINYIN) return null
            val id = (profile.engineProfile as? EngineProfile.Rime)?.schemaId ?: return null
            if (DoublePinyinSchemes.find(id) == null) return null
            return when {
                profile.layout.kind == LayoutKind.ALPHABETIC -> DirectAuxLayout(shape, emptyList(), false)
                profile.layout == InputLayout.MERGED14 -> DirectAuxLayout(shape, merged14Groups, true)
                profile.layout.kind == LayoutKind.MERGED ->
                    CustomKeyboardLayouts.find(profile.layout.id)?.mergedGroups?.takeIf { it.isNotEmpty() }
                        ?.let { DirectAuxLayout(shape, it, false) }
                else -> null
            }
        }
    }
}

/**
 * 统一辅助码的按键（用户 12-01：进 1.16）。间接辅助用「辅」，直接辅助保留原始双拼按键串并在引擎里并行解码：
 *
 * - 26 键或自建双拼合并键选了形码表（双拼方案 › 辅助码）：「辅」后打两个形码字母自动收起，数字 1–5 是声调。
 * - 26 键没选形码表、九键、14 键：「辅」后键区换成 笔画 + 声调 小键盘（AuxCodePad），点「完成」或再按「辅」收起。
 * - 实体键盘：` 当「辅」，后面字母是形码（没选形码表时 h s p n z 是笔画），1–5 是声调；
 *   开了「数字键直接打声调」时，打字中直接按 1–5 给刚打完的字补声调。
 *
 * 只在按键队列里调用（[handle]、[onResult]），会话不跨线程改；界面只读 [label]。
 * 辅助码没开时 [handle] 第一行就返回，[onResult] 也是，打字一点不多做（延迟门禁）。
 */
internal class AuxCodeController(private val service: XimeInputMethodService) {
    private val session = AuxCodeSession()
    private var tables: AuxCodeTables? = null
    private var tablesShape: String? = null
    private val allowedCache = HashMap<String, String?>()
    private var shapePairs = emptyList<String>()

    /** 候选栏拼音后面显示的辅助码（“辅 ky·ˋ_”）；没有时为空。 */
    @Volatile var label: String = ""
        private set

    /** 「辅」开着、正在补码（九键 / 14 键 / 没选形码表的 26 键这时显示笔画声调小键盘）。 */
    @Volatile var open: Boolean = false
        private set

    /** 开着时是不是用小键盘（不是字母形码）。 */
    @Volatile var padOpen: Boolean = false
        private set

    companion object {
        /** 屏幕上「辅」键送的键。 */
        const val KEY = "aux_code"
        const val PAD_PREFIX = "aux_"
        const val DONE = "aux_done"
        const val CANCEL = "aux_cancel"
        const val BACK = "aux_back"
        /** 旧版合并开关（笔画+声调），仅用于向后兼容读取默认值；新版拆分为 [STROKE_KEY] 与 [TONE_KEY]。 */
        const val ENABLED_KEY = "aux_code_enabled"
        /** 笔画筛选开关（展开候选页底部五笔画 + 引导输入 hspnz + 无形码表时的双拼直接笔画），默认关。 */
        const val STROKE_KEY = "aux_code_stroke"
        /** 声调筛选开关（引导输入 1–5 或对称 6–9、0 筛声调），默认关。 */
        const val TONE_KEY = "aux_code_tone"
        /** 未选独立形码表但开启了「笔画筛选」时，双拼直接辅助复用五笔画（hspnz，如 dep → 的）。 */
        const val STROKE_DIRECT_SCHEMA = "stroke"
        /** 「数字键直接打声调」，默认关：打拼音时输入 1–5 或对称 6–9、0 直接给当前音节加声调（触屏角标/长按/数字行与实体键盘通用）。 */
        const val TONE_DIGITS_KEY = "aux_code_tone_digits"
        /** 双拼直接辅助（两键双拼后直接敲 1–2 键形码，无需引导键，不显示「辅」键）。 */
        const val AUTO_KEY = "aux_code_auto"
        /** 分号键 ; 引导辅助码（打拼音时按 ; 引导形码、五笔画或声调，空闲按 ; 正常上屏分号，不显示「辅」键）。 */
        const val SEMICOLON_KEY = "aux_code_semicolon"
        /** 大写字母输入形码（打拼音时用 Shift 或长按输入大写字母追加 1–2 码形码，如 xiaoLD / xnLD，不显示「辅」键）。 */
        const val UPPERCASE_KEY = "aux_code_uppercase"
        /** 候选栏右侧显式显示独立「辅」按钮，默认关（仅在需要点「辅」键引导时打开）。 */
        const val CHIP_KEY = "aux_code_show_chip"

        /** 左手 1–5 与右手对称 6–9、0 均映射为 1–5 声调（6→1 阴平、7→2 阳平、8→3 上声、9→4 去声、0→5 轻声）。 */
        fun toneOfDigit(c: Char): Char? = when (c) {
            in '1'..'5' -> c
            in '6'..'9' -> '1' + (c - '6')
            '0' -> '5'
            else -> null
        }

        fun hasShapeTable(prefs: android.content.SharedPreferences): Boolean =
            SpellingPatches.AuxCode.of(prefs.getString(SpellingPatches.AUX_CODE_KEY, null)) != null

        fun strokeEnabled(prefs: android.content.SharedPreferences): Boolean =
            if (prefs.contains(STROKE_KEY)) prefs.getBoolean(STROKE_KEY, false)
            else prefs.getBoolean(ENABLED_KEY, false)

        fun toneEnabled(prefs: android.content.SharedPreferences): Boolean =
            if (prefs.contains(TONE_KEY)) prefs.getBoolean(TONE_KEY, false)
            else prefs.getBoolean(ENABLED_KEY, false)

        /** 已选形码表且未显式关闭过「双拼直接辅助」时默认开启，避免已选形码表的老配置升级后直辅静默失效；手动关掉后保持 false。 */
        fun directEnabled(prefs: android.content.SharedPreferences): Boolean =
            if (prefs.contains(AUTO_KEY)) prefs.getBoolean(AUTO_KEY, false) else hasShapeTable(prefs)

        /** 已选形码表且未显式关闭过「分号键引导辅助码」时默认开启，全拼与双拼选表后可直接按 ; 引导辅助码。 */
        fun semicolonEnabled(prefs: android.content.SharedPreferences): Boolean =
            if (prefs.contains(SEMICOLON_KEY)) prefs.getBoolean(SEMICOLON_KEY, false) else hasShapeTable(prefs)

        fun enabled(prefs: android.content.SharedPreferences): Boolean =
            strokeEnabled(prefs) ||
                toneEnabled(prefs) ||
                prefs.getBoolean(TONE_DIGITS_KEY, false) ||
                hasShapeTable(prefs)

        /** 这个键盘、这个方案能用辅助码：中文全拼 / 双拼，键上是字母或九键数字的布局（内置、自建、合并键都算），见 [LayoutFeatures]。 */
        fun layoutSupports(profile: InputProfile): Boolean =
            com.kingzcheung.xime.settings.LayoutFeatures.supports(com.kingzcheung.xime.settings.LayoutFeature.AUX_CODE, profile)

        /** 键面上能直接敲字母或双字母对（26 键、14 键、自建字母/合并键）：可用于输入小鹤/自然码等字母形码；九键数字键不可直接敲字母形码。 */
        fun layoutCanTypeShapeLetters(profile: InputProfile): Boolean =
            profile.layout.kind == LayoutKind.ALPHABETIC || profile.layout.kind == LayoutKind.MERGED

        /**
         * 本机形码表（自然码辅助码 / 小鹤形码）是否对当前 [profile] 生效：
         * 全拼（[InputScheme.PINYIN]）与本机双拼（[InputScheme.DOUBLE_PINYIN]）且键面能敲字母（或连着实体键盘）均可使用形码表筛字；
         * 无引导四键直打仅限双拼（见 [DirectAuxLayout]），全拼通过 `;` 引导、大写字母或候选栏「辅」键触发；
         * 九键（无实体键盘时）及自带码表规则的独立外部方案（如小鹤音形、万象）不叠加本机形码表。
         */
        fun shapeAuxSupports(profile: InputProfile, hardwareConnected: Boolean = false): Boolean {
            if (profile.language != InputLanguage.CHINESE || profile.mode != InputMode.KEYBOARD) return false
            if (!layoutCanTypeShapeLetters(profile) && !hardwareConnected) return false
            return when (profile.scheme) {
                InputScheme.PINYIN -> true
                InputScheme.DOUBLE_PINYIN -> {
                    val id = (profile.engineProfile as? EngineProfile.Rime)?.schemaId ?: return false
                    DoublePinyinSchemes.find(id) != null
                }
                else -> false
            }
        }

        /**
         * 点「辅」后是否弹出笔画+声调小键盘（[AuxCodePad]）：
         * - 实体键盘或未开启「笔画与声调辅助」时绝不弹小键盘；
         * - 已选字母形码表（小鹤/自然码）且当前布局支持敲字母/合并字母（26 键、14 键、自建合并键）时走键面形码，不弹小键盘；
         * - 仅在开启「笔画与声调辅助」且（未选形码表，或当前为九键无法敲字母形码）时弹小键盘。
         */
        internal fun shouldUsePad(
            hardware: Boolean,
            strokeToneEnabled: Boolean,
            hasShapeSchema: Boolean,
            canTypeShapeLetters: Boolean,
        ): Boolean {
            if (hardware || !strokeToneEnabled) return false
            return !hasShapeSchema || !canTypeShapeLetters
        }
    }

    private fun prefs() = SettingsPreferences.getPrefsPublic(service)

    private fun strokeOn(): Boolean = strokeEnabled(prefs())

    private fun toneOn(): Boolean = toneEnabled(prefs())

    private fun strokeOrToneOn(): Boolean = strokeOn() || toneOn()

    private fun semicolonTriggerOn(): Boolean = semicolonEnabled(prefs())

    private fun uppercaseAuxOn(): Boolean = prefs().getBoolean(UPPERCASE_KEY, false)

    private fun shapeSchema(): String? = SpellingPatches.auxCode(service)?.schemaId

    private fun activeShapeSchema(
        profile: InputProfile = service.uiState.value.inputProfile,
        hardware: Boolean = service.hasHardwareKeyboard,
    ): String? = shapeSchema()?.takeIf { shapeAuxSupports(profile, hardware) }

    private fun available(hardware: Boolean = service.hasHardwareKeyboard): Boolean {
        val state = service.uiState.value
        if (state.isAsciiMode || !layoutSupports(state.inputProfile)) return false
        return strokeOrToneOn() || toneDigitsOn() || activeShapeSchema(state.inputProfile, hardware) != null
    }

    /** 当前组合是否挂着有效的辅助码筛选条件（供九键滑行备选等跳过未筛同音词）。 */
    fun hasActiveConditions(): Boolean = !session.isEmpty

    private fun hasActiveOrQueuedComposition(): Boolean =
        service.candidateState.value.isComposing || !service.rimeEngine.readQueuedComposition()?.input.isNullOrEmpty()

    /** 分号引导开关已就绪（供主线程按键回调把分号排入按键队列，避免连打时主线程 isComposing 尚未刷新而提前当标点上屏）。 */
    fun semicolonTriggerArmed(): Boolean {
        if (!semicolonTriggerOn()) return false
        val state = service.uiState.value
        if (state.isAsciiMode || DoublePinyinSchemes.usesSemicolon(state.currentSchemaId)) return false
        return strokeOrToneOn() || activeShapeSchema(state.inputProfile) != null
    }

    /**
     * 当前方案正在组词时，分号 `;` 是否作为间接辅助码引导键（`xiao;ld` / `xn;ld` / `;hspnz` / `;1-5`）：
     * 微软双拼等本身把 `;` 当韵母（`ing`）的方案始终优先归韵母编码，不拦截。
     */
    fun semicolonTriggersAux(): Boolean = semicolonTriggerArmed() && hasActiveOrQueuedComposition()

    /**
     * 触屏角标、九键长按气泡等经 `onCommitText` 送出的字符，是否应转交辅助码处理（而非直接把首选连同字符顶上屏）：
     * 1) 开启「数字键直接打声调」或正在补码时输入的 `1–5` 与右手对称 `6–9、0`；
     * 2) 开启「分号键引导辅助码」时在组词中输入的 `;` / `；`；
     * 3) 开启「大写字母输入形码」且选了形码表时在拼音组词中长按选出的大写字母 `A–Z`。
     */
    fun acceptsCommittedText(text: String): String? {
        val state = service.uiState.value
        if (state.isAsciiMode || !layoutSupports(state.inputProfile) || !hasActiveOrQueuedComposition()) return null
        val c = text.singleOrNull() ?: return null
        return when {
            toneOfDigit(c) != null && ((open && (toneOn() || toneDigitsOn())) || toneDigitsOn()) -> text
            (c == ';' || c == '；') && semicolonTriggersAux() -> ";"
            c in 'A'..'Z' && uppercaseAuxAppliesToCurrentInput(hardwareEvent = null) -> text
            else -> null
        }
    }

    private fun uppercaseAuxAppliesToCurrentInput(hardwareEvent: KeyEvent?): Boolean {
        if (!uppercaseAuxOn() || activeShapeSchema(hardware = hardwareEvent != null) == null) return false
        if (service.keyboardViewModel.shiftMode.value == com.kingzcheung.xime.viewmodel.ShiftMode.CAPS) return false
        if (hardwareEvent?.isCapsLockOn == true && !hardwareEvent.isShiftPressed) return false
        val input = service.rimeEngine.readQueuedComposition()?.input?.takeIf { it.isNotEmpty() }
            ?: service.candidateState.value.inputText
        if (input.isEmpty() || isUnicodeCodeInput(input) || input.all { it in 'A'..'Z' }) return false
        if (session.shapeCountAtEnd(input) >= 2) return false
        return input.last().let { it in 'a'..'z' || it == '\'' }
    }

    private fun directShapeSchema(profile: InputProfile): String? = activeShapeSchema(profile)
        ?: STROKE_DIRECT_SCHEMA.takeIf { strokeOn() }

    @Synchronized private fun tables(): AuxCodeTables {
        val shape = activeShapeSchema()
        tables?.let { if (tablesShape == shape) return it }
        return AuxCodeTables.load(service, shape).also { tables = it; tablesShape = shape; allowedCache.clear() }
    }

    @Synchronized private fun allowed(codes: String): String? {
        val currentTables = tables()
        return allowedCache.getOrPut(codes) { currentTables.allowed(codes, shapePairs) }
    }

    @Volatile private var warmed = false

    /** 开着辅助码时，第一次打字就在后台读字表，第一次按「辅」不用等（读一遍约几百毫秒）。 */
    private fun warm() {
        if (warmed) return
        warmed = true
        // 没开时不读表（以后打开了，第一次按「辅」时再读）；每次打字都不再来问。
        if (!available()) return
        Thread({ runCatching { tables() } }, "aux-code-tables").apply { isDaemon = true; start() }
    }

    /** 「辅」后是否用笔画+声调小键盘：仅当当前选了形码表且布局可敲字母时走字母形码，否则按开启的笔画/声调辅助弹小键盘。 */
    private fun usesPad(hardware: Boolean): Boolean {
        val profile = service.uiState.value.inputProfile
        return shouldUsePad(
            hardware = hardware,
            strokeToneEnabled = strokeOrToneOn(),
            hasShapeSchema = activeShapeSchema(profile) != null,
            canTypeShapeLetters = layoutCanTypeShapeLetters(profile),
        )
    }

    private fun toneDigitsOn(): Boolean = prefs().getBoolean(TONE_DIGITS_KEY, false)

    /** 实体键盘的 1–5 与对称 6–9、0 要不要交给辅助码（主线程，按键还没排队时问）：补码开着，或开了「数字键直接打声调」且正在打字。 */
    fun takesHardwareDigit(keyCode: Int, event: KeyEvent): Boolean {
        if (keyCode !in KeyEvent.KEYCODE_0..KeyEvent.KEYCODE_9 || event.isShiftPressed || event.isCtrlPressed ||
            event.isAltPressed || event.isMetaPressed) return false
        if (open && (toneOn() || toneDigitsOn())) return true
        val digitText = ('0' + (keyCode - KeyEvent.KEYCODE_0)).toString()
        if (service.keyRouter.unicodeCodeDigit(digitText) || service.keyRouter.continuesPhraseCode(digitText)) return false
        return toneDigitsOn() && service.candidateState.value.isComposing && available(hardware = true)
    }

    /**
     * 退格先退当前音节末尾的辅助码（声调、形码、笔画或刚打开的引导态），每个辅助码键与普通字母一样各消耗一次删除；
     * 当前末尾没有可退辅助码时返回 false，由调用方继续正常删拼音字母/数字。
     */
    fun consumeDelete(publish: (RimeProcessResult?) -> Unit): Boolean {
        if (session.isEmpty && !open) return false
        var consumed = false
        val result = service.rimeEngine.editAuxCode { input ->
            consumed = session.backspace(input)
            if (consumed) session.spec(::allowed) else null
        }
        if (consumed) {
            refreshState()
            publish(result)
        }
        return consumed
    }

    /**
     * 按键队列里每个键先问这里；返回 true 表示辅助码用掉了这个键，[publish] 已经交出了新候选。
     * 没开辅助码、也没在补码时只比几个字符串就返回 false。
     */
    fun handle(key: String, hardwareEvent: KeyEvent?, exactSwipe: Boolean = false,
               isShifted: Boolean = false, publish: (RimeProcessResult?) -> Unit): Boolean {
        prepareDirect()
        val queuedLen = service.rimeEngine.readQueuedComposition()?.input?.length ?: 0
        flushPendingDirectTable(waitIfReady = maxOf(service.candidateState.value.inputText.length, queuedLen) >= 2)
        val hardware = hardwareEvent != null
        val single = key.singleOrNull()
        val tone = single?.let(::toneOfDigit)
        val semicolonAux = key == ";" && !hardwareEvent.hasModifiersExceptShift() && semicolonTriggerArmed()
        val uppercaseChar = single?.takeIf {
            it.isLetter() && (isShifted || hardwareEvent?.isShiftPressed == true || it in 'A'..'Z') &&
                !hardwareEvent.hasCtrlAltMeta()
        }
        val toneDigitCandidate = tone != null && toneDigitsOn() &&
            service.keyboardViewModel.keyboardState.value !is com.kingzcheung.xime.ui.keyboard.KeyboardLayoutState.Number &&
            !service.keyRouter.unicodeCodeDigit(key) && !service.keyRouter.continuesPhraseCode(key)
        val candidate = key == KEY || key.startsWith(PAD_PREFIX) || (key == SpellingPatches.AUX_CODE_TRIGGER && hardware) ||
            semicolonAux || toneDigitCandidate || (uppercaseChar != null && uppercaseAuxOn()) || !session.isEmpty
        if (!candidate) return false
        if (!available(hardware) || (padOpen && !strokeOrToneOn())) {
            if (!session.isEmpty || open || padOpen) reset()
            if (!available(hardware)) return key == KEY || key.startsWith(PAD_PREFIX)
        }
        if (!hasActiveOrQueuedComposition() && session.isEmpty) return key == KEY || key.startsWith(PAD_PREFIX)
        var consumed = false
        var closeAfter = false
        val result = service.rimeEngine.editAuxCode { input ->
            consumed = operate(key, tone, toneDigitCandidate, semicolonAux, uppercaseChar, hardware, hardwareEvent, isShifted, input, exactSwipe)
            if (!consumed) {
                // 补码时按了别的键（空格、回车、标点、候选、Shift+大写字母）：先收起，键照常处理。
                if (session.isOpen) { session.close(); closeAfter = true }
                return@editAuxCode null
            }
            session.spec(::allowed)
        }
        if (consumed || closeAfter) refreshState()
        if (consumed) publish(result)
        return consumed
    }

    private fun KeyEvent?.hasCtrlAltMeta(): Boolean =
        this != null && (isCtrlPressed || isAltPressed || isMetaPressed)

    private fun KeyEvent?.hasModifiersExceptShift(): Boolean =
        this != null && (isShiftPressed || isCtrlPressed || isAltPressed || isMetaPressed)

    private fun operate(
        key: String,
        tone: Char?,
        toneDigitCandidate: Boolean,
        semicolonAux: Boolean,
        uppercaseChar: Char?,
        hardware: Boolean,
        hardwareEvent: KeyEvent?,
        isShifted: Boolean,
        input: String,
        exactSwipe: Boolean,
    ): Boolean {
        session.prune(input)
        when {
            key == KEY || key == SpellingPatches.AUX_CODE_TRIGGER || semicolonAux -> {
                if (!session.toggle(input)) return input.isEmpty() && key == KEY
                // 分号引导只在字母键盘上敲形码/五笔画 hspnz/数字声调，不把 26 键替换成小键盘；点候选栏「辅」才按需弹小键盘。
                padOpen = session.isOpen && key == KEY && usesPad(hardware)
                if (session.isOpen && !padOpen) {
                    val profile = service.uiState.value.inputProfile
                    val pairs = when {
                        profile.layout == InputLayout.MERGED14 -> merged14Groups
                        profile.layout.kind == LayoutKind.MERGED ->
                            CustomKeyboardLayouts.find(profile.layout.id)?.mergedGroups.orEmpty()
                        else -> emptyList()
                    }
                    if (shapePairs != pairs) {
                        shapePairs = pairs
                        allowedCache.clear()
                    }
                }
                return true
            }
            key == DONE -> { session.close(); return true }
            key == CANCEL -> {
                while (session.isOpen && session.backspace(input)) { /* 退到收起 */ }
                return true
            }
            key == BACK -> { session.backspace(input); return true }
            key.startsWith(PAD_PREFIX) -> {
                val code = key.removePrefix(PAD_PREFIX).singleOrNull() ?: return true
                if (!session.isOpen) session.toggle(input)
                when {
                    code in "hspnz" && strokeOn() -> session.add(code.uppercaseChar())
                    toneOfDigit(code) != null && toneOn() -> session.add(toneOfDigit(code)!!)
                }
                return true
            }
            key == "delete" || key == "backspace" -> return session.backspace(input)
            uppercaseChar != null && uppercaseAuxAppliesToCurrentInput(hardwareEvent) && input.isNotEmpty() -> {
                return session.addShapeAtEnd(input, uppercaseChar.lowercaseChar())
            }
            session.isOpen -> {
                val c = key.singleOrNull() ?: return false
                // 按住或单次 Shift 打大写英文字母（如打完 1 码辅码紧接着打 Bug）：收起补码，大写字母交给中英混输。
                if (isShifted || hardwareEvent?.isShiftPressed == true ||
                    (c in 'A'..'Z' && service.uiState.value.inputProfile.layout.kind != LayoutKind.MERGED)) {
                    return false
                }
                val letter = c.lowercaseChar()
                when {
                    tone != null && (toneOn() || toneDigitsOn()) -> {
                        session.add(tone)
                        if (!padOpen && ((!tables().hasShapes && !strokeOn()) || session.shapeCount() >= 2)) session.autoClose()
                        return true
                    }
                    c.isDigit() -> {
                        session.close()
                        return false
                    }
                    letter in 'a'..'z' && !padOpen -> {
                        if (tables().hasShapes) {
                            val tap = !hardware && !exactSwipe && shapePairs.any { it.first() == letter }
                            session.add(if (tap) AuxCodeSession.mergedShape(letter) else letter)
                            if (session.shapeCount() >= 2) session.autoClose()
                            return true
                        }
                        if (strokeOn() && letter in "hspnz") { session.add(letter.uppercaseChar()); return true }
                        // 没选形码表时别的字母：收起，照常打拼音。
                        session.close()
                        return false
                    }
                    else -> return false
                }
            }
            tone != null && toneDigitCandidate && input.isNotEmpty() -> return session.addToneAtEnd(input, tone)
            else -> return false
        }
    }

    private fun refreshState() {
        open = session.isOpen
        if (!open) padOpen = false
        label = session.label()
        val shown = label
        val padShown = padOpen
        val openShown = open
        service.mainHandler.post {
            val current = service.candidateState.value
            if (current.auxCodeLabel != shown || current.auxCodePad != padShown || current.auxCodeOpen != openShown)
                service.candidateState.value = current.copy(auxCodeLabel = shown, auxCodePad = padShown, auxCodeOpen = openShown)
        }
    }

    // 只有按键队列可发布表。后台任务只计算字节，不会在切到导入方案/关闭直接辅助后把旧表写回来。
    private var directSchema: String? = null
    private var directLayout: DirectAuxLayout? = null
    private var pendingTable: FutureTask<ByteArray>? = null
    private var cachedDirectLayout: DirectAuxLayout? = null
    private var cachedDirectBytes: ByteArray? = null

    fun prepareDirect(refresh: Boolean = false) {
        val state = service.uiState.value
        if (!available() && (!session.isEmpty || open || padOpen)) reset()
        val schema = if (state.isAsciiMode) "" else state.currentSchemaId
        if (!refresh && schema == directSchema) return
        val want = if (schema.isNotEmpty() && directEnabled(prefs()))
            DirectAuxLayout.resolve(state.inputProfile, directShapeSchema(state.inputProfile)) else null
        val previous = directSchema
        directSchema = schema
        if (previous != null && directLayout == want) return
        pendingTable?.cancel(false)
        pendingTable = null
        directLayout = want
        if (want == null) {
            service.rimeEngine.setAuxAuto(ByteArray(0))
            return
        }
        val cached = cachedDirectBytes?.takeIf { cachedDirectLayout == want }
        if (cached != null) {
            service.rimeEngine.setAuxAuto(cached)
            return
        }
        service.rimeEngine.setAuxAuto(ByteArray(0))
        val assets = service.assets
        val task = FutureTask { AuxCodeTables.directTable({ assets.open(it) }, want.shape, want.pairs, want.fourteen) }
        pendingTable = task
        Thread(task, "aux-code-auto").apply { isDaemon = true; start() }
    }

    private fun flushPendingDirectTable(waitIfReady: Boolean) {
        val task = pendingTable ?: return
        if (!task.isDone && !waitIfReady) return
        pendingTable = null
        val targetLayout = directLayout
        runCatching { task.get() }.onSuccess { bytes ->
            if (targetLayout != null) {
                cachedDirectLayout = targetLayout
                cachedDirectBytes = bytes
            }
            service.rimeEngine.setAuxAuto(bytes)
        }.onFailure {
            directLayout = null
            android.util.Log.w("AuxCode", "Cannot load the direct shape table", it)
        }
    }

    /** 每次交出候选前（按键队列里）：输入变了就同步，删到条件前面或上屏了就去掉。没在用辅助码时什么都不做。 */
    fun onResult(result: RimeProcessResult) {
        if (result.inputText.length == 1) prepareDirect(refresh = true)
        flushPendingDirectTable(waitIfReady = result.inputText.length >= 2)
        if (session.isEmpty) {
            if (!warmed && directLayout == null && result.inputText.isNotEmpty()) warm()
            return
        }
        if (session.prune(result.inputText)) refreshState()
    }

    fun reset() {
        if (session.isEmpty && label.isEmpty() && !open) return
        session.reset()
        service.rimeEngine.clearAuxCode()
        refreshState()
    }
}
