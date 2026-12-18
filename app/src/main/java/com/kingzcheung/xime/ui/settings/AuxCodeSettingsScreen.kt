package com.kingzcheung.xime.ui.settings

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.twotone.Abc
import androidx.compose.material.icons.twotone.AutoAwesome
import androidx.compose.material.icons.twotone.Code
import androidx.compose.material.icons.twotone.Dialpad
import androidx.compose.material.icons.twotone.FilterAlt
import androidx.compose.material.icons.twotone.Gesture
import androidx.compose.material.icons.twotone.GraphicEq
import androidx.compose.material.icons.twotone.TouchApp
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import com.kingzcheung.xime.service.AuxCodeController
import com.kingzcheung.xime.settings.DoublePinyinSchemes
import com.kingzcheung.xime.settings.SettingsPreferences
import com.kingzcheung.xime.ui.i18n.Text
import com.kingzcheung.xime.ui.keyboard.toggleKeySlide
import com.kingzcheung.xime.ui.keyboard.KeyboardInputPreferences

/**
 * 语言与方案 › 辅助码：按功能拆分为「字形辅助」「笔画辅助」「声调辅助」与「引导入口」，互不强绑。
 * 中排分号键属于通用键盘布局开关（统一在「键盘布局 › 26 键」与自定义布局中设置），本页不再重复放置布局开关。
 */
@Composable
internal fun AuxCodeSettingsContent(back: () -> Unit) {
    val context = LocalContext.current
    val prefs = remember(context) { SettingsPreferences.getPrefsPublic(context) }
    val keyboardPrefs = com.kingzcheung.xime.ui.keyboard.rememberKeyboardInputPreferences()
    var stroke by remember(keyboardPrefs.auxCodeStroke) {
        mutableStateOf(AuxCodeController.strokeEnabled(prefs))
    }
    var tone by remember(keyboardPrefs.auxCodeTone) {
        mutableStateOf(AuxCodeController.toneEnabled(prefs))
    }
    var toneDigits by remember(keyboardPrefs.auxCodeToneDigits) {
        mutableStateOf(prefs.getBoolean(AuxCodeController.TONE_DIGITS_KEY, false))
    }
    var direct by remember(keyboardPrefs.auxCodeDirect, keyboardPrefs.doublePinyinAuxCode) {
        mutableStateOf(AuxCodeController.directEnabled(prefs))
    }
    var fullPinyinDirect by remember(keyboardPrefs.auxCodeFullPinyinDirect, keyboardPrefs.doublePinyinAuxCode) {
        mutableStateOf(prefs.getBoolean(AuxCodeController.FULL_PINYIN_AUTO_KEY, false))
    }
    var uppercaseAux by remember(keyboardPrefs.auxCodeUppercase) {
        mutableStateOf(prefs.getBoolean(AuxCodeController.UPPERCASE_KEY, false))
    }
    var semicolonAux by remember(keyboardPrefs.auxCodeSemicolon, keyboardPrefs.doublePinyinAuxCode) {
        mutableStateOf(AuxCodeController.semicolonEnabled(prefs))
    }
    var showChip by remember(keyboardPrefs.auxCodeShowChip) {
        mutableStateOf(prefs.getBoolean(AuxCodeController.CHIP_KEY, false))
    }
    val currentSchemaId = remember(context) { SettingsPreferences.getCurrentSchema(context) }
    val currentSchemaUsesSemicolon = remember(currentSchemaId) {
        DoublePinyinSchemes.usesSemicolon(currentSchemaId)
    }
    val hasShapeTable = keyboardPrefs.doublePinyinAuxCode
    val hasDirectSource = hasShapeTable || stroke
    val hasGuidedSource = hasShapeTable || stroke || tone
    // 12-13：键盘滑动筛笔画是各中文键盘「键上滑动」里的一项；这里列出哪些键盘选了它，开关一次改三个中文键盘。
    val strokeKeyboards = listOf(com.kingzcheung.xime.ui.keyboard.SlideKeyboard.CHINESE_LETTERS, com.kingzcheung.xime.ui.keyboard.SlideKeyboard.MERGED, com.kingzcheung.xime.ui.keyboard.SlideKeyboard.T9)
    val strokeOn = strokeKeyboards.filter { keyboardPrefs.keySlides[it] == com.kingzcheung.xime.ui.keyboard.KeySlide.STROKE }

    KeyboardSettingsScaffold("辅助码", back, preview = true, modifier = Modifier.testTag("aux-code-settings")) { modifier ->
        Column(modifier.settingsVerticalScroll().padding(horizontal = 16.dp).padding(bottom = 88.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp)) {
            Text("字形、笔画与声调可各自独立开启，均不会自动显示「辅」键，所有辅助码均按正常字符逐键退格回删。独立四码音形方案（小鹤音形、五笔、仓颉）在「语言与方案」中直接启用，无需在此配置。",
                style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)

            Column(Modifier.settingsSearchAnchor("形码")) {
                SettingsSection(title = "字形辅助") {
                    DoublePinyinAuxCodeSetting(keyboardPrefs)
                    HorizontalDivider()
                    SettingsToggleItem(Icons.TwoTone.AutoAwesome, "双拼直接辅助",
                        when {
                            !direct || !hasDirectSource -> "关闭 · 不做无引导直接拆码"
                            hasShapeTable -> "直接辅助 · 双拼两码后直接敲 1–2 键形码（如 xnld），切回全拼自动停用，不显示「辅」键"
                            else -> "直接辅助 · 双拼两码后直接敲五笔画 hspnz，不显示「辅」键"
                        },
                        checked = direct && hasDirectSource,
                        lockMessage = if (!hasDirectSource) "请先选择形码表或开启笔画筛选" else null,
                        onCheckedChange = { on ->
                            prefs.edit().putBoolean(AuxCodeController.AUTO_KEY, on).apply()
                            direct = on
                        })
                    HorizontalDivider()
                    // 12-13：全拼直接辅助默认关。全拼两码会撞简拼（xiaold 也是「小老弟」），只认拼音里不会出现的两码。
                    SettingsToggleItem(Icons.TwoTone.AutoAwesome, "全拼直接辅助",
                        if (!fullPinyinDirect || !hasShapeTable) "关闭 · 全拼用分号（xiao;ld）或大写（xiaoLD）补形码"
                        else "全拼打完拼音直接接两码形码（如 xiaold → 小），只认拼音里不会出现的两码（ld、nz 可以，zh、an 会当拼音）；" +
                            "完整拼音照常，和简拼撞码时常用词仍排前（xiaold 也是「小老弟」），不显示「辅」键",
                        checked = fullPinyinDirect && hasShapeTable,
                        lockMessage = if (!hasShapeTable) "请先选择形码表" else null,
                        onCheckedChange = { on ->
                            prefs.edit().putBoolean(AuxCodeController.FULL_PINYIN_AUTO_KEY, on).apply()
                            fullPinyinDirect = on
                        })
                    HorizontalDivider()
                    SettingsToggleItem(Icons.TwoTone.Abc, "大写字母输入形码",
                        "全拼与双拼打拼音时用 Shift 或长按输入大写字母筛形码（如 xiaoLD、xnLD；开启后组词中按 Shift 不再直接切英文首字母），空闲与大写锁定仍正常输入英文",
                        checked = uppercaseAux && hasShapeTable,
                        lockMessage = if (!hasShapeTable) "请先选择形码表" else null,
                        onCheckedChange = { on ->
                            prefs.edit().putBoolean(AuxCodeController.UPPERCASE_KEY, on).apply()
                            uppercaseAux = on
                        })
                }
            }

            SettingsSection(title = "笔画辅助") {
                Column(Modifier.settingsSearchAnchor("笔画筛选")) {
                    SettingsToggleItem(Icons.TwoTone.FilterAlt, "笔画筛选",
                        "全拼、九键、14 键与双拼通用：展开候选页底部显示五笔画筛选，也可配合引导键输入 hspnz 筛字",
                        checked = stroke, onCheckedChange = { on ->
                            prefs.edit().putBoolean(AuxCodeController.STROKE_KEY, on).apply()
                            stroke = on
                        })
                }
                HorizontalDivider()
                SettingsToggleItem(Icons.TwoTone.Gesture, "键盘滑动筛笔画",
                    "打拼音时在键盘上划横、竖、撇、点、折筛字。" + (if (strokeOn.isEmpty()) "现在没有键盘选它"
                        else "现在用它的：" + strokeOn.joinToString("、") { it.title.substringBefore('（') }) +
                        "；开它会让中文字母键盘、合并键、九键的滑动都换成笔画，单独某个键盘在「按键与手势 › 键上滑动」选",
                    checked = strokeOn.isNotEmpty(),
                    onCheckedChange = { on ->
                        strokeKeyboards.fold(keyboardPrefs) { acc, kb -> acc.toggleKeySlide(kb, com.kingzcheung.xime.ui.keyboard.KeySlide.STROKE, on) }.save(context)
                    })
            }

            SettingsSection(title = "声调辅助") {
                Column(Modifier.settingsSearchAnchor("声调筛选")) {
                    SettingsToggleItem(Icons.TwoTone.GraphicEq, "声调筛选",
                        "配合分号键、「辅」键或实体键盘 ` 引导输入 1–5（或右手对称 6–9、0）按声调筛字",
                        checked = tone, onCheckedChange = { on ->
                            prefs.edit().putBoolean(AuxCodeController.TONE_KEY, on).apply()
                            tone = on
                        })
                }
                HorizontalDivider()
                Column(Modifier.settingsSearchAnchor("数字键直接打声调")) {
                    SettingsToggleItem(Icons.TwoTone.Dialpad, "数字键直接打声调",
                        "触屏布局通用：打拼音后输入左手 1–5 或右手对称 6–9、0 直接给当前音节标 1–5 声（含九键长按数字、角标数字与数字行）；物理键盘保持数字选词，用 ; 或 ` 引导声调",
                        checked = toneDigits, onCheckedChange = { on ->
                            prefs.edit().putBoolean(AuxCodeController.TONE_DIGITS_KEY, on).apply()
                            toneDigits = on
                        })
                }
            }

            SettingsSection(title = "引导入口") {
                SettingsToggleItem(Icons.TwoTone.Code, "分号键引导辅助码",
                    if (currentSchemaUsesSemicolon)
                        "当前双拼方案已将 ; 用作 ing 韵母，打字中分号优先输入韵母；全拼与其他双拼可按 ; 引导已开启的形码、笔画或声调"
                    else
                        "打拼音时按 ; 引导已开启的形码、五笔画 hspnz 或声调（如 xiao;ld），空闲按 ; 正常输入分号，不显示「辅」键",
                    checked = semicolonAux && hasGuidedSource,
                    lockMessage = if (!hasGuidedSource) "请先选择形码表，或开启笔画筛选、声调筛选" else null,
                    onCheckedChange = { on ->
                        prefs.edit().putBoolean(AuxCodeController.SEMICOLON_KEY, on).apply()
                        semicolonAux = on
                    })
                SettingsNote(
                    if (keyboardPrefs.qwertySemicolonKey || currentSchemaUsesSemicolon)
                        "26 键中排分号键已开启，可在「键盘布局 › 26 键」或自定义布局编辑中统一调整"
                    else
                        "也可使用 V 键角标或物理键盘输入分号；需要在 26 键中排常驻分号键可前往「键盘布局 › 26 键」开启",
                    jumps = listOf("键盘布局 › 26 键"),
                )
                HorizontalDivider()
                SettingsToggleItem(Icons.TwoTone.TouchApp, "候选栏显示「辅」键",
                    "打拼音时候选栏右侧显示独立「辅」按钮，点按后输入形码或弹出已开启的笔画/声调小键盘",
                    checked = showChip && hasGuidedSource,
                    lockMessage = if (!hasGuidedSource) "请先选择形码表，或开启笔画筛选、声调筛选" else null,
                    onCheckedChange = { on ->
                        prefs.edit().putBoolean(AuxCodeController.CHIP_KEY, on).apply()
                        showChip = on
                    })
            }
        }
    }
}
