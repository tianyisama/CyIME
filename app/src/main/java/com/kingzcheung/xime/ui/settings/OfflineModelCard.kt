package com.kingzcheung.xime.ui.settings

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.twotone.HelpOutline
import androidx.compose.material.icons.automirrored.twotone.ShortText
import androidx.compose.material.icons.outlined.Visibility
import androidx.compose.material.icons.twotone.AutoAwesome
import androidx.compose.material.icons.twotone.EditNote
import androidx.compose.material.icons.twotone.Mic
import androidx.compose.material.icons.twotone.SpaceBar
import androidx.compose.material.icons.twotone.Spellcheck
import androidx.compose.material.icons.twotone.Tune
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Surface
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.foundation.shape.RoundedCornerShape
import com.kingzcheung.xime.model.ModelDownloadState
import com.kingzcheung.xime.model.ModelManager
import com.kingzcheung.xime.settings.InputLanguage
import com.kingzcheung.xime.settings.LanguagePreferences
import com.kingzcheung.xime.settings.SettingsPreferences
import com.kingzcheung.xime.speech.AsrModelManager
import com.kingzcheung.xime.speech.DeviceTier
import com.kingzcheung.xime.speech.SpeechModelCatalog
import com.kingzcheung.xime.speech.SpeechModelSelection
import com.kingzcheung.xime.speech.SpeechPlan
import com.kingzcheung.xime.speech.SpeechPlanner
import com.kingzcheung.xime.speech.SpeechPolicy
import com.kingzcheung.xime.speech.SpeechScenario
import com.kingzcheung.xime.ui.i18n.Text
import com.kingzcheung.xime.ui.theme.MaterialLevel
import com.kingzcheung.xime.ui.theme.VisualStyles
import com.kingzcheung.xime.ui.theme.visualMaterial
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.util.Locale

internal const val SECOND_PASS_NONE = "none"

/** 一次识别或二次校正的单个模型选项（不展开 M × N 笛卡尔积列表）。 */
internal data class SingleStageModelOption(
    val id: String,
    val label: String,
    val detail: String,
    val catalogIds: List<String>,
)

/** 复听前后对比表的一行（从 speech-policy.json 实时求值）。 */
internal data class ReplayComparisonMetric(
    val languageLabel: String,
    val offCer: String,
    val onCer: String,
)

internal fun enabledSpeechChoiceLanguages(context: android.content.Context): List<InputLanguage> =
    InputLanguage.speech.filter {
        when (it) {
            InputLanguage.JAPANESE -> LanguagePreferences.japaneseOn(context)
            in InputLanguage.senseVoiceOnly -> it in LanguagePreferences.enabled(context)
            else -> true
        }
    }

internal fun formatDictationOverviewStatus(
    languages: List<InputLanguage>,
    manual: Map<InputLanguage, String?>,
): String {
    val configurable = languages.filter {
        it == InputLanguage.CHINESE || it == InputLanguage.ENGLISH || it == InputLanguage.JAPANESE
    }
    val hand = configurable.filter { manual[it] != null }
    return when {
        hand.isEmpty() -> "全部自动"
        configurable.size > 1 && hand.size == configurable.size -> "全部手动"
        hand.size == 1 && configurable.size > 1 -> "${hand[0].displayName}手动 · 其余自动"
        hand.size == 1 -> "手动指定"
        else -> "${hand.size} 种语言手动"
    }
}

internal fun formatReplayModeLabel(value: String?): String = when (value) {
    AsrModelManager.QWEN_OFF -> "不复听"
    AsrModelManager.QWEN_ON -> "始终复听"
    else -> "自动复听"
}

private fun catalogIdOfPolicyModel(policyId: String): String? = when (policyId) {
    "paraformer" -> SpeechModelCatalog.PARAFORMER
    "zipformer" -> SpeechModelCatalog.ZIPFORMER
    "sensevoice" -> SpeechModelCatalog.SENSEVOICE
    "xasr" -> SpeechModelCatalog.XASR
    "xstream" -> SpeechModelCatalog.XSTREAM
    "qwen3" -> SpeechModelCatalog.QWEN3_ASR_06B
    "zipformer-ja-fp32" -> SpeechModelCatalog.ZIPFORMER_JA
    "zipformer-ja-int8" -> SpeechModelCatalog.ZIPFORMER_JA_INT8
    else -> null
}

private fun choiceDisplayLabel(id: String, language: InputLanguage): String {
    val raw = SpeechPlanner.label(id)
    return if (language == InputLanguage.JAPANESE) raw.removePrefix("日语 ") else raw
}

/** 将底层组合 ID（如 "paraformer:sensevoice,xasr"、"xstream:"、":sensevoice"）拆解为（一次识别, 二次校正）。 */
internal fun splitDictationPlanId(planId: String, language: InputLanguage): Pair<String, String> {
    val (draft, steps) = SpeechPlanner.parseId(planId)
    if (draft == null) {
        val whole = steps.firstOrNull() ?: "sensevoice"
        return whole to SECOND_PASS_NONE
    }
    val second = when {
        steps.isEmpty() -> SECOND_PASS_NONE
        "xasr" in steps && language == InputLanguage.CHINESE -> "xasr"
        else -> steps.lastOrNull() ?: SECOND_PASS_NONE
    }
    return draft to second
}

/** 将独立的（一次识别, 二次校正）合成为 AsrModelManager 支持的组合 ID。 */
internal fun composeDictationPlanId(
    language: InputLanguage,
    primaryId: String,
    secondPassId: String,
    allowedChoices: List<String>,
): String {
    if (primaryId == "sensevoice") return ":sensevoice"
    val candidates = when (secondPassId) {
        SECOND_PASS_NONE -> listOf("$primaryId:")
        "xasr" -> listOf("$primaryId:sensevoice,xasr", "$primaryId:sensevoice", "$primaryId:")
        "sensevoice" -> listOf("$primaryId:sensevoice", "$primaryId:")
        else -> listOf("$primaryId:$secondPassId", "$primaryId:")
    }
    return candidates.firstOrNull { it in allowedChoices }
        ?: allowedChoices.firstOrNull { it.startsWith("$primaryId:") }
        ?: allowedChoices.firstOrNull()
        ?: ":sensevoice"
}

private fun primaryStageLabel(primaryId: String): String = when (primaryId) {
    "xstream" -> "X-ASR 流式"
    "paraformer" -> "Paraformer"
    "zipformer" -> "Zipformer"
    "zipformer-ja-int8" -> "Zipformer 轻量"
    "zipformer-ja-fp32" -> "Zipformer 原版"
    "sensevoice" -> "SenseVoice"
    else -> primaryId
}

private fun secondStageLabel(secondId: String): String = when (secondId) {
    SECOND_PASS_NONE -> "不使用"
    "sensevoice" -> "SenseVoice"
    "xasr" -> "X-ASR 整句"
    else -> secondId
}

private fun primaryOptionsForLanguage(
    language: InputLanguage,
    ready: Set<String>,
    currentPrimaryId: String,
): List<SingleStageModelOption> = when (language) {
    InputLanguage.CHINESE -> buildList {
        add(SingleStageModelOption("xstream", "X-ASR 流式", "边说边出字 · 134 MB", listOf(SpeechModelCatalog.XSTREAM)))
        add(SingleStageModelOption("paraformer", "Paraformer", "边说边出字 · 226 MB", listOf(SpeechModelCatalog.PARAFORMER)))
        if (SpeechModelCatalog.ZIPFORMER in ready || currentPrimaryId == "zipformer") {
            add(SingleStageModelOption("zipformer", "Zipformer", "边说边出字 · 133 MB", listOf(SpeechModelCatalog.ZIPFORMER)))
        }
        add(SingleStageModelOption("sensevoice", "SenseVoice", "停顿后整句出字 · 228 MB", listOf(SpeechModelCatalog.SENSEVOICE)))
    }
    InputLanguage.ENGLISH -> listOf(
        SingleStageModelOption("paraformer", "Paraformer", "边说边出字 · 226 MB", listOf(SpeechModelCatalog.PARAFORMER)),
        SingleStageModelOption("sensevoice", "SenseVoice", "停顿后整句出字 · 228 MB", listOf(SpeechModelCatalog.SENSEVOICE)),
    )
    InputLanguage.JAPANESE -> listOf(
        SingleStageModelOption("zipformer-ja-int8", "Zipformer 轻量", "说话时显示预览，停顿后定稿 · 153 MB", listOf(SpeechModelCatalog.ZIPFORMER_JA_INT8)),
        SingleStageModelOption("zipformer-ja-fp32", "Zipformer 原版", "说话时显示预览，停顿后定稿 · 586 MB", listOf(SpeechModelCatalog.ZIPFORMER_JA)),
        SingleStageModelOption("sensevoice", "SenseVoice", "停顿后整句出字 · 228 MB", listOf(SpeechModelCatalog.SENSEVOICE)),
    )
    else -> listOf(
        SingleStageModelOption("sensevoice", "SenseVoice", "停顿后整句出字 · 228 MB", listOf(SpeechModelCatalog.SENSEVOICE)),
    )
}

private fun secondPassOptionsFor(
    language: InputLanguage,
    primaryId: String,
    allowedChoices: List<String>,
): List<SingleStageModelOption> {
    val none = SingleStageModelOption(
        id = SECOND_PASS_NONE,
        label = "不使用",
        detail = if (primaryId == "sensevoice" || language == InputLanguage.JAPANESE) {
            "当前一次识别模型本身为整句定稿，无需二次校正"
        } else {
            "不做二次校正，直接采用一次识别结果"
        },
        catalogIds = emptyList(),
    )
    if (primaryId == "sensevoice" || language == InputLanguage.JAPANESE) return listOf(none)
    return buildList {
        add(none)
        if ("$primaryId:sensevoice" in allowedChoices) {
            add(
                SingleStageModelOption(
                    id = "sensevoice",
                    label = "SenseVoice",
                    detail = "停顿后重新识别并校正同音字 · 228 MB",
                    catalogIds = listOf(SpeechModelCatalog.SENSEVOICE),
                ),
            )
        }
        if ("$primaryId:sensevoice,xasr" in allowedChoices) {
            add(
                SingleStageModelOption(
                    id = "xasr",
                    label = "X-ASR 整句",
                    detail = "停顿后结合整句模型定稿（需 SenseVoice 与 X-ASR 整句）· 136 MB",
                    catalogIds = listOf(SpeechModelCatalog.SENSEVOICE, SpeechModelCatalog.XASR),
                ),
            )
        }
    }
}

private fun formatPlanMetricsSummary(
    policy: SpeechPolicy?,
    language: InputLanguage,
    planId: String,
): String? {
    val p = policy ?: return null
    val code = when (language) {
        InputLanguage.CHINESE -> "zh"
        InputLanguage.JAPANESE -> "ja"
        InputLanguage.ENGLISH -> "en"
        else -> return null
    }
    val plan = runCatching { SpeechPlanner.evaluate(p, code, planId, true) }.getOrNull() ?: return null
    val cer = plan.expectedCer
    val speed = runCatching { SpeechPlanner.speed(p, plan, DeviceTier.PHONE) }.getOrDefault(Double.NaN)
    val parts = buildList {
        if (!cer.isNaN()) add("错字率 %.1f%%".format(Locale.ROOT, cer))
        if (!speed.isNaN()) add("耗时 %.2f 秒/秒".format(Locale.ROOT, speed))
    }
    return parts.takeIf { it.isNotEmpty() }?.joinToString(" · ")
}

private fun resolveEffectiveAutoPlanId(
    manager: AsrModelManager,
    language: InputLanguage,
    autoPlan: SpeechPlan?,
    ready: Set<String>,
): String {
    if (autoPlan != null) {
        return SpeechPlanner.idOf(autoPlan.draft, autoPlan.steps.map { it.model })
    }
    val runtimeMode = runCatching { manager.getSelectedModelId(language) }.getOrNull()
    val runtimePlan = runtimeMode?.let { runCatching { manager.planIdOfMode(it) }.getOrNull() }
    if (runtimePlan != null) {
        return runtimePlan
    }
    return when (language) {
        InputLanguage.ENGLISH -> when {
            SpeechModelCatalog.PARAFORMER in ready && SpeechModelCatalog.SENSEVOICE in ready -> "paraformer:sensevoice"
            SpeechModelCatalog.PARAFORMER in ready -> "paraformer:"
            else -> ":sensevoice"
        }
        InputLanguage.JAPANESE -> when {
            SpeechModelCatalog.ZIPFORMER_JA in ready -> "zipformer-ja-fp32:"
            SpeechModelCatalog.ZIPFORMER_JA_INT8 in ready -> "zipformer-ja-int8:"
            SpeechModelCatalog.SENSEVOICE in ready -> ":sensevoice"
            else -> "zipformer-ja-int8:"
        }
        else -> {
            val mode = runCatching { manager.getSelectedModelId(language) }.getOrNull()
            mode?.let { runCatching { manager.planIdOfMode(it) }.getOrNull() } ?: ":sensevoice"
        }
    }
}

private fun resolveAutoPlanLabel(
    manager: AsrModelManager,
    language: InputLanguage,
    autoPlan: SpeechPlan?,
    ready: Set<String>,
): String {
    if (autoPlan == null && speechPacks(language).none { it in ready }) {
        return "待下载语音包"
    }
    return choiceDisplayLabel(resolveEffectiveAutoPlanId(manager, language, autoPlan, ready), language)
}

/**
 * 「语音输入」子页：原生分段语种切换 + 「自动选择」整行开关 + 独立解耦的「一次识别」与「二次校正」两项设置。
 */
@Composable
internal fun SpeechDictationModelSubPage(
    onNavigateToSetupGuide: () -> Unit = {},
    onChoiceChanged: () -> Unit = {},
) {
    val context = LocalContext.current
    val manager = remember { AsrModelManager(context) }
    val policy = remember { runCatching { SpeechPolicy.load(context) }.getOrNull() }
    val models by ModelManager.modelsFlow.collectAsState()
    val downloads by ModelManager.downloadStates.collectAsState()
    val languages = remember { enabledSpeechChoiceLanguages(context) }
    var selectedLangIndex by remember { mutableStateOf(0) }
    val currentLanguage = languages.getOrElse(selectedLangIndex) { InputLanguage.CHINESE }

    val previousManual = remember { mutableStateMapOf<InputLanguage, String>() }
    var ready by remember { mutableStateOf(emptySet<String>()) }
    var plans by remember {
        mutableStateOf(languages.associateWith { runCatching { manager.plannedDictation(it) }.getOrNull() })
    }
    var autoPlans by remember {
        mutableStateOf(languages.associateWith { runCatching { manager.autoDictation(it) }.getOrNull() })
    }
    var manual by remember {
        mutableStateOf(
            languages.associateWith { lang ->
                manager.manualDictation(lang)?.also { previousManual[lang] = it }
            },
        )
    }
    var choiceVersion by remember { mutableStateOf(0) }
    var pickingPrimary by remember { mutableStateOf(false) }
    var pickingSecondPass by remember { mutableStateOf(false) }

    LaunchedEffect(Unit) {
        withContext(Dispatchers.IO) { ModelManager.loadFromRemote(context) }
    }
    LaunchedEffect(models, downloads, choiceVersion) {
        withContext(Dispatchers.IO) {
            val packs = (SpeechModelSelection.primaryIds + listOf(SpeechModelCatalog.ZIPFORMER_JA))
                .distinct()
                .filter { runCatching { manager.selection(it).ready }.getOrDefault(false) }
                .toSet()
            ready = if (runCatching { manager.isXasrReady() }.getOrDefault(false)) packs + SpeechModelCatalog.XASR else packs
            plans = languages.associateWith { manager.plannedDictation(it) }
            autoPlans = languages.associateWith { manager.autoDictation(it) }
            manual = languages.associateWith { lang ->
                manager.manualDictation(lang)?.also { previousManual[lang] = it }
            }
        }
    }

    fun triggerDownload(id: String) {
        ModelManager.getModel(id)?.let { ModelManager.downloadModelInBackground(context, it) }
    }

    val allowedChoices = remember(currentLanguage) { manager.dictationChoices(currentLanguage) }
    val picked = manual[currentLanguage]
    val isAuto = picked == null
    val autoLabel = resolveAutoPlanLabel(manager, currentLanguage, autoPlans[currentLanguage], ready)
    val effectivePlanId = picked ?: resolveEffectiveAutoPlanId(manager, currentLanguage, autoPlans[currentLanguage], ready)
    val (activePrimaryId, activeSecondId) = splitDictationPlanId(effectivePlanId, currentLanguage)
    val primaryOptions = remember(currentLanguage, ready, activePrimaryId) {
        primaryOptionsForLanguage(currentLanguage, ready, activePrimaryId)
    }
    val secondOptions = remember(currentLanguage, activePrimaryId, allowedChoices) {
        secondPassOptionsFor(currentLanguage, activePrimaryId, allowedChoices)
    }

    fun applyManualStages(nextPrimary: String, nextSecond: String) {
        val nextPlanId = composeDictationPlanId(currentLanguage, nextPrimary, nextSecond, allowedChoices)
        val (resolvedPrimary, resolvedSecond) = splitDictationPlanId(nextPlanId, currentLanguage)
        val neededCatalogIds = buildList {
            catalogIdOfPolicyModel(resolvedPrimary)?.let(::add)
            when (resolvedSecond) {
                "sensevoice" -> add(SpeechModelCatalog.SENSEVOICE)
                "xasr" -> {
                    add(SpeechModelCatalog.SENSEVOICE)
                    add(SpeechModelCatalog.XASR)
                }
            }
        }.distinct()
        neededCatalogIds.filter { it !in ready }.forEach(::triggerDownload)
        previousManual[currentLanguage] = nextPlanId
        manager.setManualDictation(currentLanguage, nextPlanId)
        manual = manual + (currentLanguage to nextPlanId)
        choiceVersion++
        onChoiceChanged()
    }

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .settingsSearchAnchor("中文语音")
            .testTag("speech-language:${currentLanguage.id}"),
        verticalArrangement = Arrangement.spacedBy(16.dp),
    ) {
        if (languages.size > 1) {
            SettingsSegmented(
                options = languages,
                selected = currentLanguage,
                label = { it.displayName },
                tag = "speech-lang-tab",
                key = { it.id },
                onSelect = { selectedLangIndex = languages.indexOf(it).coerceAtLeast(0) },
            )
        }

        if (allowedChoices.isNotEmpty()) {
            val primaryReady = catalogIdOfPolicyModel(activePrimaryId)?.let { it in ready } ?: true
            val secondReady = when (activeSecondId) {
                SECOND_PASS_NONE -> true
                "sensevoice" -> SpeechModelCatalog.SENSEVOICE in ready
                "xasr" -> SpeechModelCatalog.SENSEVOICE in ready && SpeechModelCatalog.XASR in ready
                else -> true
            }
            val currentMetrics = formatPlanMetricsSummary(policy, currentLanguage, effectivePlanId)

            SettingsSection(title = "识别方式", searchKey = "手动指定") {
                Box(Modifier.testTag("speech-choice:${currentLanguage.id}:auto")) {
                    SettingsToggleItem(
                        icon = Icons.TwoTone.AutoAwesome,
                        title = "自动选择",
                        subtitle = when {
                            !isAuto -> "已手动指定 · ${choiceDisplayLabel(picked, currentLanguage)}"
                            autoLabel == "待下载语音包" -> "下载下方语音包后自动选用合适模型"
                            else -> "当前使用 $autoLabel"
                        },
                        checked = isAuto,
                        onCheckedChange = { useAuto ->
                            if (useAuto) {
                                manager.setManualDictation(currentLanguage, null)
                                manual = manual + (currentLanguage to null)
                            } else {
                                val fallback = previousManual[currentLanguage]
                                    ?.takeIf { it in allowedChoices }
                                    ?: effectivePlanId.takeIf { it in allowedChoices }
                                    ?: allowedChoices.firstOrNull()
                                if (fallback != null) {
                                    previousManual[currentLanguage] = fallback
                                    manager.setManualDictation(currentLanguage, fallback)
                                    manual = manual + (currentLanguage to fallback)
                                }
                            }
                            choiceVersion++
                            onChoiceChanged()
                        },
                    )
                }
                SettingsRowDivider()
                Box(Modifier.testTag("speech-primary:${currentLanguage.id}")) {
                    SettingsItem(
                        icon = Icons.TwoTone.Mic,
                        title = "一次识别",
                        subtitle = when {
                            isAuto -> "说话时使用的首轮识别模型（点此可手动指定）"
                            !primaryReady -> "所选模型尚未下载，点击可重选或触发下载"
                            else -> primaryOptions.firstOrNull { it.id == activePrimaryId }?.detail ?: "说话时使用的首轮识别模型"
                        },
                        status = primaryStageLabel(activePrimaryId),
                        statusTone = if (!isAuto && !primaryReady) SettingsStatusTone.WARNING else SettingsStatusTone.NEUTRAL,
                        showArrow = true,
                        onClick = { pickingPrimary = true },
                    )
                }
                SettingsRowDivider()
                Box(Modifier.testTag("speech-second:${currentLanguage.id}")) {
                    SettingsItem(
                        icon = Icons.TwoTone.Spellcheck,
                        title = "二次校正",
                        subtitle = when {
                            activePrimaryId == "sensevoice" || currentLanguage == InputLanguage.JAPANESE ->
                                "当前一次识别已为整句定稿，无需二次校正"
                            activeSecondId == SECOND_PASS_NONE ->
                                "不使用二次校正，直接采用一次识别结果"
                            !isAuto && !secondReady ->
                                "所选校正模型尚未下载，点击可切换或触发下载"
                            else ->
                                secondOptions.firstOrNull { it.id == activeSecondId }?.detail ?: "停顿后复核校正一次识别结果"
                        },
                        status = secondStageLabel(activeSecondId),
                        statusTone = if (!isAuto && !secondReady) SettingsStatusTone.WARNING else SettingsStatusTone.NEUTRAL,
                        showArrow = true,
                        onClick = { pickingSecondPass = true },
                    )
                }
            }

            val summaryLine = buildString {
                append(speechPlanSummary(currentLanguage, plans[currentLanguage], ready))
                if (currentMetrics != null) {
                    append(" 公开测试集参考：")
                    append(currentMetrics)
                    append("。")
                }
            }
            SettingsNote(summaryLine)
        } else {
            SettingsSection(title = "识别方式") {
                SettingsListRow(
                    title = "${currentLanguage.displayName}语音识别",
                    detail = speechPlanSummary(currentLanguage, plans[currentLanguage], ready),
                    trailing = {
                        Text(
                            text = "SenseVoice",
                            style = MaterialTheme.typography.labelMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.padding(end = 12.dp),
                        )
                    },
                )
            }
        }

        val missing = speechPacks(currentLanguage).filter { it !in ready }
        if (missing.isNotEmpty()) {
            SettingsSection(title = "可下载的语音包") {
                missing.forEachIndexed { index, id ->
                    if (index > 0) SettingsRowDivider()
                    ModelPackDownloadRow(id = id, downloads = downloads, onDownload = { triggerDownload(id) })
                }
            }
        }

        SettingsSection(title = "配置向导") {
            SettingsItem(
                icon = Icons.TwoTone.Tune,
                title = "按设备推荐配置",
                subtitle = "根据设备性能与日常用法引导下载语音模型",
                onClick = onNavigateToSetupGuide,
                showArrow = true,
            )
        }
    }

    if (pickingPrimary) {
        StageModelPickerDialog(
            title = "一次识别",
            options = primaryOptions,
            selectedId = activePrimaryId,
            ready = ready,
            metricsForOption = { opt ->
                val candidatePlan = composeDictationPlanId(currentLanguage, opt.id, activeSecondId, allowedChoices)
                formatPlanMetricsSummary(policy, currentLanguage, candidatePlan)
            },
            tagPrefix = "speech-primary-option:${currentLanguage.id}",
            onDismiss = { pickingPrimary = false },
            onSelect = { chosenPrimary ->
                pickingPrimary = false
                applyManualStages(chosenPrimary, activeSecondId)
            },
        )
    }

    if (pickingSecondPass) {
        StageModelPickerDialog(
            title = "二次校正",
            options = secondOptions,
            selectedId = activeSecondId,
            ready = ready,
            metricsForOption = { opt ->
                val candidatePlan = composeDictationPlanId(currentLanguage, activePrimaryId, opt.id, allowedChoices)
                formatPlanMetricsSummary(policy, currentLanguage, candidatePlan)
            },
            tagPrefix = "speech-second-option:${currentLanguage.id}",
            footnote = if (secondOptions.size == 1) {
                "当前一次识别模型在停顿后直接输出整句定稿，无需叠加二次校正。"
            } else {
                "选「不使用」时只运行一次识别模型，省去停顿后的二次计算。"
            },
            onDismiss = { pickingSecondPass = false },
            onSelect = { chosenSecond ->
                pickingSecondPass = false
                applyManualStages(activePrimaryId, chosenSecond)
            },
        )
    }
}

@Composable
private fun StageModelPickerDialog(
    title: String,
    options: List<SingleStageModelOption>,
    selectedId: String,
    ready: Set<String>,
    metricsForOption: (SingleStageModelOption) -> String?,
    tagPrefix: String,
    footnote: String? = null,
    onDismiss: () -> Unit,
    onSelect: (String) -> Unit,
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(title) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                options.forEach { option ->
                    val selected = option.id == selectedId
                    val downloaded = option.catalogIds.all { it in ready }
                    val metrics = metricsForOption(option)
                    val choose = { onSelect(option.id) }
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .heightIn(min = 56.dp)
                            .clickable(onClick = choose)
                            .padding(vertical = 6.dp)
                            .testTag("$tagPrefix:${option.id}"),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        RadioButton(selected = selected, onClick = choose)
                        Spacer(Modifier.width(8.dp))
                        Column(Modifier.weight(1f)) {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Text(
                                    text = option.label,
                                    style = MaterialTheme.typography.bodyLarge,
                                    fontWeight = if (selected) FontWeight.Medium else FontWeight.Normal,
                                )
                                if (!downloaded) {
                                    Spacer(Modifier.width(6.dp))
                                    Text(
                                        text = "未下载",
                                        style = MaterialTheme.typography.labelSmall,
                                        color = MaterialTheme.colorScheme.primary,
                                    )
                                }
                            }
                            Text(
                                text = option.detail,
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                            if (metrics != null) {
                                Text(
                                    text = metrics,
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                        }
                    }
                }
                if (!footnote.isNullOrEmpty()) {
                    Text(
                        text = footnote,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(top = 8.dp),
                    )
                }
            }
        },
        confirmButton = {
            TextButton(onClick = onDismiss) { Text("关闭") }
        },
    )
}

/**
 * 「录音转写」与「实时字幕」复听策略详情子页（原生分段控件与列表卡片）。
 */
@Composable
internal fun SpeechReplaySubPage(
    scenario: SpeechScenario,
    onModeChanged: () -> Unit = {},
) {
    val context = LocalContext.current
    val manager = remember { AsrModelManager(context) }
    val models by ModelManager.modelsFlow.collectAsState()
    val downloads by ModelManager.downloadStates.collectAsState()
    val isRec = scenario == SpeechScenario.FILE

    var currentMode by remember(scenario) { mutableStateOf(manager.manualQwen(scenario)) }
    var refineReady by remember { mutableStateOf(false) }
    var captionsRefined by remember { mutableStateOf(false) }

    val comparison = remember(scenario) {
        runCatching {
            val policy = SpeechPolicy.load(context)
            val langs = listOf("zh" to "中文", "en" to "英文", "ja" to "日语")
            val rows = langs.map { (code, name) ->
                val col = SpeechPlanner.column(policy, scenario, code)
                val off = SpeechPlanner.evaluate(policy, col, "paraformer:sensevoice", canFuse = !isRec).expectedCer
                val on = SpeechPlanner.evaluate(policy, col, "paraformer:sensevoice,qwen3", canFuse = false).expectedCer
                val displayName = if (isRec && code == "ja") "$name *" else name
                ReplayComparisonMetric(
                    languageLabel = displayName,
                    offCer = if (off.isNaN()) "—" else "%.1f%%".format(Locale.ROOT, off),
                    onCer = if (on.isNaN()) "—" else "%.1f%%".format(Locale.ROOT, on),
                )
            }
            val offSpeed = SpeechPlanner.speed(
                policy,
                SpeechPlanner.evaluate(policy, "zh", "paraformer:sensevoice", !isRec),
                DeviceTier.PHONE,
            )
            val onSpeed = SpeechPlanner.speed(
                policy,
                SpeechPlanner.evaluate(policy, "zh", "paraformer:sensevoice,qwen3", false),
                DeviceTier.PHONE,
            )
            val speedText = if (offSpeed.isNaN() || onSpeed.isNaN()) {
                "—"
            } else {
                "%.2f 秒 → %.2f 秒".format(Locale.ROOT, offSpeed, onSpeed)
            }
            rows to speedText
        }.getOrElse { emptyList<ReplayComparisonMetric>() to "—" }
    }

    LaunchedEffect(models, downloads, currentMode, scenario) {
        refineReady = withContext(Dispatchers.IO) { runCatching { manager.isQwen3Ready() }.getOrDefault(false) }
        captionsRefined = withContext(Dispatchers.IO) { manager.captionRefinerDir("zh") != null }
    }

    val replayModes = remember { listOf<String?>(null, AsrModelManager.QWEN_OFF, AsrModelManager.QWEN_ON) }

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .then(if (isRec) Modifier.settingsSearchAnchor("千问再听一遍") else Modifier),
        verticalArrangement = Arrangement.spacedBy(16.dp),
    ) {
        SettingsSection(title = "复听方式") {
            SettingsChoiceRow(
                title = "整段复听",
                searchKey = if (isRec) "千问再听一遍" else "实时字幕",
                detail = when (currentMode) {
                    AsrModelManager.QWEN_OFF -> "只做首轮识别，不调用精修模型复听"
                    AsrModelManager.QWEN_ON -> if (refineReady) "每次均使用精修模型额外识别一遍" else "每次均额外识别一遍（需先下载精修模型）"
                    else -> "仅在测试表现更优、设备算力足够且模型已下载时自动启用"
                },
            ) {
                SettingsSegmented(
                    options = replayModes,
                    selected = currentMode,
                    label = ::formatReplayModeLabel,
                    tag = "speech-qwen:${scenario.id}",
                    key = {
                        when (it) {
                            AsrModelManager.QWEN_OFF -> "off"
                            AsrModelManager.QWEN_ON -> "on"
                            else -> "auto"
                        }
                    },
                    onSelect = { next ->
                        manager.setManualQwen(scenario, next)
                        currentMode = next
                        onModeChanged()
                    },
                )
            }
        }

        SettingsSection(title = "整段精修", searchKey = if (isRec) "精修语音包" else "实时字幕") {
            Box(Modifier.testTag("speech-refine-row")) {
                SettingsListRow(
                    title = when {
                        !refineReady -> "精修模型未下载"
                        isRec -> "精修模型已下载"
                        captionsRefined -> "实时字幕已启用精修"
                        else -> "实时字幕默认不使用精修"
                    },
                    detail = when {
                        !refineReady && isRec -> "下载后可在转写结束后整段复听并修正错字，不影响日常语音输入"
                        !refineReady -> "精修模型体积较大，下载后方可在「始终复听」中使用"
                        isRec -> "转写结束后自动检查并修正整段录音中的同音错字"
                        captionsRefined -> "后台复听完成后自动修正已显示的字幕"
                        else -> "精修计算耗时高于实时语速，自动模式下字幕不启用整段精修"
                    },
                    trailing = {
                        Text(
                            text = if (refineReady) "已就绪" else "838 MB",
                            style = MaterialTheme.typography.labelMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.padding(end = 12.dp),
                        )
                    },
                )
            }
            if (!refineReady) {
                SettingsRowDivider()
                ModelPackDownloadRow(
                    id = SpeechModelCatalog.QWEN3_ASR_06B,
                    downloads = downloads,
                    onDownload = {
                        ModelManager.getModel(SpeechModelCatalog.QWEN3_ASR_06B)
                            ?.let { ModelManager.downloadModelInBackground(context, it) }
                    },
                )
            }
        }

        SpeechCollapsibleDetails(
            summary = "对比复听前后的错字率与耗时",
            tag = "speech-replay-comparison:${scenario.id}",
        ) {
            val (rows, speedText) = comparison
            Surface(
                modifier = Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(12.dp),
                color = MaterialTheme.colorScheme.surfaceContainerLow,
                shadowElevation = 0.dp,
            ) {
                Column(
                    Modifier
                        .fillMaxWidth()
                        .visualMaterial(VisualStyles.current, 12.dp, level = MaterialLevel.RAISED),
                ) {
                    rows.forEachIndexed { idx, metric ->
                        if (idx > 0) SettingsRowDivider()
                        SettingsListRow(
                            title = metric.languageLabel,
                            detail = "",
                            trailing = {
                                Text(
                                    text = "${metric.offCer} → ${metric.onCer}",
                                    style = MaterialTheme.typography.bodyMedium.copy(fontFeatureSettings = "tnum"),
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    modifier = Modifier.padding(end = 12.dp),
                                )
                            },
                        )
                    }
                    SettingsRowDivider()
                    SettingsListRow(
                        title = "每秒语音耗时",
                        detail = "",
                        trailing = {
                            Text(
                                text = speedText,
                                style = MaterialTheme.typography.bodyMedium.copy(fontFeatureSettings = "tnum"),
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.padding(end = 12.dp),
                            )
                        },
                    )
                }
            }
            SettingsNote(
                "左侧为不复听，右侧为复听。" + if (isRec) {
                    "中英文对照公开录音人工稿。* 日语对照一段会议的 Whisper large-v3 机器稿，可能低估错字率。"
                } else {
                    "三种语言均对照公开录音人工稿。"
                },
            )
        }

        if (isRec) {
            TranscribeSettingsEntry()
        }
    }
}

/**
 * 「标点与空格」详情子页：原生预览卡片 + 标准 SettingsToggleItem 分组。
 */
@Composable
internal fun SpeechPunctuationSubPage(onPunctuationChanged: () -> Unit = {}) {
    val context = LocalContext.current
    val primary = MaterialTheme.colorScheme.primary
    var autoPunctuation by remember { mutableStateOf(SettingsPreferences.isSttAutoPunctuation(context)) }
    var pauseSpace by remember { mutableStateOf(SettingsPreferences.isSttPauseSpace(context)) }
    var comma by remember { mutableStateOf(SettingsPreferences.isSttPunctuationComma(context)) }
    var period by remember { mutableStateOf(SettingsPreferences.isSttPunctuationPeriod(context)) }
    var question by remember { mutableStateOf(SettingsPreferences.isSttPunctuationQuestion(context)) }
    var trailing by remember { mutableStateOf(SettingsPreferences.isSttPunctuationTrailing(context)) }
    val arabicNumbers = remember { SettingsPreferences.isSttArabicNumbers(context) }

    val previewSentence = remember(autoPunctuation, pauseSpace, comma, period, question, trailing, arabicNumbers, primary) {
        val gap = if (pauseSpace) " " else ""
        buildAnnotatedString {
            append("明天开会")
            if (autoPunctuation && comma) {
                withStyle(SpanStyle(color = primary, fontWeight = FontWeight.SemiBold)) { append("，") }
            } else {
                append(gap)
            }
            append("带")
            if (arabicNumbers) {
                withStyle(SpanStyle(color = primary, fontWeight = FontWeight.SemiBold)) { append("2") }
            } else {
                append("两")
            }
            append("份资料")
            if (autoPunctuation && period) {
                withStyle(SpanStyle(color = primary, fontWeight = FontWeight.SemiBold)) { append("。") }
            } else {
                append(gap)
            }
            append("你能来吗")
            if (autoPunctuation && question && trailing) {
                withStyle(SpanStyle(color = primary, fontWeight = FontWeight.SemiBold)) { append("？") }
            }
        }
    }

    Column(
        modifier = Modifier.fillMaxWidth().settingsSearchAnchor("语音标点"),
        verticalArrangement = Arrangement.spacedBy(16.dp),
    ) {
        SpeechNativePreviewCard(
            headerIcon = Icons.Outlined.Visibility,
            headerLabel = "效果预览",
        ) {
            androidx.compose.material3.Text(
                text = previewSentence,
                fontSize = 18.sp,
                lineHeight = 27.sp,
                fontWeight = FontWeight.Medium,
                color = MaterialTheme.colorScheme.onSurface,
                modifier = Modifier.testTag("speech-punctuation-preview"),
            )
        }

        SettingsSection(title = "自动排版") {
            Box(Modifier.testTag("speech-auto-punctuation")) {
                SettingsToggleItem(
                    icon = Icons.TwoTone.EditNote,
                    title = "自动加标点",
                    subtitle = "按语义自动补全标点符号",
                    checked = autoPunctuation,
                    onCheckedChange = {
                        autoPunctuation = it
                        SettingsPreferences.setSttAutoPunctuation(context, it)
                        onPunctuationChanged()
                    },
                )
            }
            SettingsRowDivider()
            Box(Modifier.testTag("speech-pause-space")) {
                SettingsToggleItem(
                    icon = Icons.TwoTone.SpaceBar,
                    title = "停顿处加空格",
                    subtitle = "只在没有标点的停顿处加空格",
                    checked = pauseSpace,
                    onCheckedChange = {
                        pauseSpace = it
                        SettingsPreferences.setSttPauseSpace(context, it)
                        onPunctuationChanged()
                    },
                )
            }
        }

        if (autoPunctuation) {
            SettingsSection(title = "保留哪些标点") {
                Box(Modifier.testTag("speech-auto-punctuation:逗号、顿号、分号")) {
                    SettingsToggleItem(
                        icon = Icons.AutoMirrored.TwoTone.ShortText,
                        title = "逗号、顿号、分号",
                        subtitle = "",
                        checked = comma,
                        onCheckedChange = {
                            comma = it
                            SettingsPreferences.setSttPunctuationComma(context, it)
                        },
                    )
                }
                SettingsRowDivider()
                Box(Modifier.testTag("speech-auto-punctuation:句号")) {
                    SettingsToggleItem(
                        icon = Icons.AutoMirrored.TwoTone.ShortText,
                        title = "句号",
                        subtitle = "",
                        checked = period,
                        onCheckedChange = {
                            period = it
                            SettingsPreferences.setSttPunctuationPeriod(context, it)
                        },
                    )
                }
                SettingsRowDivider()
                Box(Modifier.testTag("speech-auto-punctuation:问号、感叹号")) {
                    SettingsToggleItem(
                        icon = Icons.AutoMirrored.TwoTone.HelpOutline,
                        title = "问号、感叹号",
                        subtitle = "",
                        checked = question,
                        onCheckedChange = {
                            question = it
                            SettingsPreferences.setSttPunctuationQuestion(context, it)
                        },
                    )
                }
                SettingsRowDivider()
                Box(Modifier.testTag("speech-auto-punctuation:末尾的标点")) {
                    SettingsToggleItem(
                        icon = Icons.TwoTone.EditNote,
                        title = "末尾的标点",
                        subtitle = "仅影响整段话的最后一个标点",
                        checked = trailing,
                        onCheckedChange = {
                            trailing = it
                            SettingsPreferences.setSttPunctuationTrailing(context, it)
                        },
                    )
                }
            }
        } else {
            SettingsNote("已暂停自动添加标点。重新开启后会沿用之前的保留项设置。")
        }
    }
}

/** 这种语言可下载并接入调度的语音包。 */
internal fun speechPacks(language: InputLanguage): List<String> = when (language) {
    InputLanguage.CHINESE -> listOf(SpeechModelCatalog.XSTREAM, SpeechModelCatalog.PARAFORMER, SpeechModelCatalog.SENSEVOICE, SpeechModelCatalog.XASR)
    InputLanguage.ENGLISH -> listOf(SpeechModelCatalog.PARAFORMER, SpeechModelCatalog.SENSEVOICE)
    InputLanguage.JAPANESE -> listOf(SpeechModelCatalog.ZIPFORMER_JA_INT8, SpeechModelCatalog.ZIPFORMER_JA, SpeechModelCatalog.SENSEVOICE)
    else -> listOf(SpeechModelCatalog.SENSEVOICE)
}

/** 当前语言识别机制的简明自然语言说明。 */
internal fun speechPlanSummary(language: InputLanguage, plan: SpeechPlan?, ready: Set<String>): String {
    if (plan != null) {
        val live = when {
            plan.draft == null -> "停顿后整句出字"
            language == InputLanguage.JAPANESE -> "说话时显示预览，停顿后定稿"
            else -> "边说边出字"
        }
        val after = when {
            plan.steps.isEmpty() -> "。"
            plan.finalModel == "xasr" -> "，停顿后整句校正。"
            else -> "，停顿后再识别校正一次。"
        }
        return live + after
    }
    return when {
        speechPacks(language).none { it in ready } -> "尚未下载该语言的本地语音包。"
        language == InputLanguage.JAPANESE -> "说话时显示预览，停顿后定稿。"
        SpeechModelCatalog.PARAFORMER in ready && SpeechModelCatalog.SENSEVOICE in ready ->
            "边说边出字，停顿后再识别校正一次。"
        else -> "停顿后整句出字。"
    }
}

/** Factual file sizes and output timing; do not invent cross-device latency, RAM or accuracy scores. */
internal fun speechModelFacts(id: String): String = when (id) {
    SpeechModelCatalog.PARAFORMER -> "中英 · 边说边出字 · 226 MB"
    SpeechModelCatalog.XSTREAM -> "中英 · 流式初稿 · 134 MB"
    SpeechModelCatalog.SENSEVOICE -> "中英日粤韩 · 停顿校正 · 228 MB"
    SpeechModelCatalog.ZIPFORMER -> "中文 · 流式初稿 · 133 MB"
    SpeechModelCatalog.ZIPFORMER_JA_INT8 -> "日语 · 轻量预览 · 153 MB"
    SpeechModelCatalog.ZIPFORMER_JA -> "日语 · 原版预览 · 586 MB"
    SpeechModelCatalog.XASR -> "中英 · 整句定稿 · 136 MB"
    SpeechModelCatalog.QWEN3_ASR_06B -> "整段复听精修 · 838 MB"
    else -> ""
}

internal fun speechPackName(id: String): String = when (id) {
    SpeechModelCatalog.PARAFORMER -> "Paraformer 流式"
    SpeechModelCatalog.XSTREAM -> "X-ASR 流式"
    SpeechModelCatalog.SENSEVOICE -> "SenseVoice 多语校正"
    SpeechModelCatalog.XASR -> "X-ASR 整句定稿"
    SpeechModelCatalog.ZIPFORMER_JA_INT8 -> "日语 Zipformer 轻量"
    SpeechModelCatalog.ZIPFORMER_JA -> "日语 Zipformer 原版"
    SpeechModelCatalog.ZIPFORMER -> "Zipformer 中文"
    SpeechModelCatalog.QWEN3_ASR_06B -> "Qwen3-ASR 0.6B 精修"
    else -> "语音包"
}

@Composable
internal fun ModelPackDownloadRow(
    id: String,
    downloads: Map<String, ModelDownloadState>,
    onDownload: () -> Unit,
) {
    val name = speechPackName(id)
    val facts = speechModelFacts(id)
    when (val state = downloads[id]) {
        is ModelDownloadState.Downloading -> {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp, vertical = 12.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        text = name,
                        style = MaterialTheme.typography.bodyLarge,
                        fontWeight = FontWeight.Medium,
                    )
                    Text(
                        text = "${(state.progress * 100).toInt()}%",
                        style = MaterialTheme.typography.bodySmall.copy(fontFeatureSettings = "tnum"),
                        color = MaterialTheme.colorScheme.primary,
                    )
                }
                LinearProgressIndicator(
                    progress = { state.progress.coerceIn(0f, 1f) },
                    modifier = Modifier.fillMaxWidth(),
                )
            }
        }
        else -> {
            SettingsListRow(
                title = name,
                detail = if (state is ModelDownloadState.Error) state.message else facts,
                detailColor = if (state is ModelDownloadState.Error) {
                    MaterialTheme.colorScheme.error
                } else {
                    androidx.compose.ui.graphics.Color.Unspecified
                },
                trailing = {
                    TextButton(
                        onClick = onDownload,
                        modifier = Modifier.testTag("speech-download:$id"),
                    ) {
                        Text(if (state is ModelDownloadState.Error) "重试" else "下载")
                    }
                },
            )
        }
    }
}
