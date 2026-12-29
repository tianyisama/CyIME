package com.kingzcheung.xime.ui.settings

import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.outlined.Edit
import androidx.compose.material.icons.twotone.Spellcheck
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text as RawText
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.kingzcheung.xime.service.VoiceCorrections
import com.kingzcheung.xime.settings.SettingsPreferences
import com.kingzcheung.xime.ui.i18n.Text

internal data class VoiceCorrectionEntry(
    val wrong: String,
    val right: String,
)

/** 解析底层持久化的多行纠错文本为有序条目（保持与 [VoiceCorrections.parse] 完全相同的去重语义）。 */
internal fun parseVoiceCorrectionEntries(raw: String): List<VoiceCorrectionEntry> {
    val map = LinkedHashMap<String, String>()
    raw.lineSequence()
        .mapNotNull(VoiceCorrections::parseLine)
        .forEach { (wrong, right) ->
            map.remove(wrong)
            map[wrong] = right
        }
    return map.entries.map { (w, r) -> VoiceCorrectionEntry(w, r) }
}

private val RULE_SEPARATORS = listOf("->", "→", "=", "\t")

internal fun isValidVoiceCorrectionKey(wrong: String): Boolean {
    val w = wrong.trim()
    return w.isNotEmpty() && RULE_SEPARATORS.none { it in w }
}

/** 将条目表序列化回 [VoiceCorrections] 识别的逐行文本格式。 */
internal fun serializeVoiceCorrectionEntries(entries: List<VoiceCorrectionEntry>): String {
    val map = LinkedHashMap<String, String>()
    for (entry in entries) {
        val w = entry.wrong.trim().replace("\n", " ").replace("\r", "")
        val r = entry.right.trim().replace("\n", " ").replace("\r", "")
        if (!isValidVoiceCorrectionKey(w) || r.isEmpty() || w == r) continue
        map.remove(w)
        map[w] = r
    }
    return map.entries.joinToString("\n") { (w, r) ->
        val needsArrow = w.any { it.isWhitespace() } || r.any { it.isWhitespace() } ||
            RULE_SEPARATORS.any { it in w || it in r }
        if (needsArrow) "$w -> $r" else "$w $r"
    }
}

/**
 * 自定义纠错详情子页：原生 Material3 设置分组样式，
 * 每条「识别错词 → 正确写法」独立成行，支持点击/长按编辑、单条删除与批量导入。
 */
@OptIn(ExperimentalFoundationApi::class)
@Composable
internal fun SpeechCorrectionSubPage(onStateChanged: () -> Unit = {}) {
    val context = LocalContext.current
    val focusManager = LocalFocusManager.current
    val scheme = MaterialTheme.colorScheme
    var enabled by remember { mutableStateOf(SettingsPreferences.isSttCorrections(context)) }
    var rawRules by remember { mutableStateOf(SettingsPreferences.getSttCorrectionsText(context)) }
    val entries = remember(rawRules) { parseVoiceCorrectionEntries(rawRules) }

    var draftWrong by remember { mutableStateOf("") }
    var draftRight by remember { mutableStateOf("") }
    var editingKey by remember { mutableStateOf<String?>(null) }
    var editWrong by remember { mutableStateOf("") }
    var editRight by remember { mutableStateOf("") }
    var batchDialogOpen by remember { mutableStateOf(false) }

    fun persist(next: List<VoiceCorrectionEntry>) {
        val text = serializeVoiceCorrectionEntries(next)
        rawRules = text
        SettingsPreferences.setSttCorrectionsText(context, text)
        onStateChanged()
    }

    fun startInlineEdit(wrongKey: String) {
        val target = entries.firstOrNull { it.wrong == wrongKey } ?: return
        editingKey = target.wrong
        editWrong = target.wrong
        editRight = target.right
    }

    fun saveInlineEdit() {
        val key = editingKey ?: return
        val w = editWrong.trim()
        val r = editRight.trim()
        if (!isValidVoiceCorrectionKey(w) || r.isEmpty() || w == r) return
        val idx = entries.indexOfFirst { it.wrong == key }
        if (idx < 0) {
            editingKey = null
            return
        }
        val next = entries.toMutableList()
        val replacement = VoiceCorrectionEntry(w, r)
        next[idx] = replacement
        if (w != key) {
            val dup = next.indexOfFirst { it.wrong == w && it !== replacement }
            if (dup >= 0) next.removeAt(dup)
        }
        persist(next)
        editingKey = null
        focusManager.clearFocus()
    }

    fun submitDraft() {
        val w = draftWrong.trim()
        val r = draftRight.trim()
        if (!isValidVoiceCorrectionKey(w) || r.isEmpty() || w == r) return
        val updated = entries.toMutableList()
        val existing = updated.indexOfFirst { it.wrong == w }
        if (existing >= 0) {
            updated[existing] = VoiceCorrectionEntry(w, r)
        } else {
            updated.add(0, VoiceCorrectionEntry(w, r))
        }
        draftWrong = ""
        draftRight = ""
        editingKey = null
        focusManager.clearFocus()
        if (!enabled) {
            enabled = true
            SettingsPreferences.setSttCorrections(context, true)
        }
        persist(updated)
    }

    Column(
        modifier = Modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(16.dp),
    ) {
        SettingsSection(title = "纠错开关") {
            Box(Modifier.testTag("speech-corrections")) {
                SettingsToggleItem(
                    icon = Icons.TwoTone.Spellcheck,
                    title = "启用自定义纠错",
                    subtitle = "识别结果上屏前，按下方条目自动替换常认错的词",
                    checked = enabled,
                    onCheckedChange = {
                        enabled = it
                        SettingsPreferences.setSttCorrections(context, it)
                        onStateChanged()
                    },
                )
            }
        }

        SettingsSection(title = "添加纠错条目") {
            Column(
                modifier = Modifier.fillMaxWidth().padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    OutlinedTextField(
                        value = draftWrong,
                        onValueChange = { draftWrong = it.replace("\n", "").replace("\r", "") },
                        label = { Text("识别错词") },
                        placeholder = { Text("熊本大雪") },
                        singleLine = true,
                        keyboardOptions = KeyboardOptions(imeAction = ImeAction.Next),
                        modifier = Modifier.weight(1f).testTag("speech-correction-input-wrong"),
                    )
                    OutlinedTextField(
                        value = draftRight,
                        onValueChange = { draftRight = it.replace("\n", "").replace("\r", "") },
                        label = { Text("正确写法") },
                        placeholder = { Text("熊本大学") },
                        singleLine = true,
                        keyboardOptions = KeyboardOptions(imeAction = ImeAction.Done),
                        keyboardActions = KeyboardActions(onDone = { submitDraft() }),
                        modifier = Modifier.weight(1f).testTag("speech-correction-input-right"),
                    )
                }
                val canAdd = isValidVoiceCorrectionKey(draftWrong) &&
                    draftRight.trim().isNotEmpty() &&
                    draftWrong.trim() != draftRight.trim()
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    TextButton(
                        onClick = { batchDialogOpen = true },
                        modifier = Modifier.testTag("speech-correction-batch"),
                    ) {
                        Text("批量导入")
                    }
                    Button(
                        onClick = ::submitDraft,
                        enabled = canAdd,
                        modifier = Modifier.testTag("speech-correction-add"),
                    ) {
                        Icon(
                            imageVector = Icons.Default.Add,
                            contentDescription = null,
                            modifier = Modifier.size(18.dp),
                        )
                        Spacer(Modifier.width(4.dp))
                        Text("添加条目")
                    }
                }
            }
        }

        val countLabel = if (entries.isEmpty()) "0 条" else "共 ${entries.size} 条"
        SettingsSection(title = "纠错词表", scope = countLabel) {
            Column(modifier = Modifier.fillMaxWidth().testTag("speech-corrections-table")) {
                if (entries.isEmpty()) {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 16.dp, vertical = 20.dp),
                        horizontalAlignment = Alignment.CenterHorizontally,
                    ) {
                        Text(
                            text = "暂无纠错条目",
                            style = MaterialTheme.typography.bodyMedium,
                            fontWeight = FontWeight.Medium,
                            color = scheme.onSurfaceVariant,
                        )
                        Spacer(Modifier.height(4.dp))
                        Text(
                            text = "在上方分别填入识别错词与正确写法，添加后逐条显示在此列表中",
                            style = MaterialTheme.typography.bodySmall,
                            color = scheme.onSurfaceVariant,
                        )
                    }
                } else {
                    entries.forEachIndexed { index, item ->
                        if (index > 0) SettingsRowDivider()
                        if (editingKey == item.wrong) {
                            val validEdit = isValidVoiceCorrectionKey(editWrong) &&
                                editRight.trim().isNotEmpty() &&
                                editWrong.trim() != editRight.trim()
                            Row(
                                modifier = Modifier
                                    .testTag("speech-correction-row:$index")
                                    .fillMaxWidth()
                                    .background(scheme.primary.copy(alpha = 0.08f))
                                    .padding(horizontal = 12.dp, vertical = 8.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(6.dp),
                            ) {
                                OutlinedTextField(
                                    value = editWrong,
                                    onValueChange = { editWrong = it.replace("\n", "").replace("\r", "") },
                                    singleLine = true,
                                    keyboardOptions = KeyboardOptions(imeAction = ImeAction.Next),
                                    modifier = Modifier.weight(1f).testTag("speech-correction-edit-wrong"),
                                )
                                Text(text = "→", color = scheme.onSurfaceVariant)
                                OutlinedTextField(
                                    value = editRight,
                                    onValueChange = { editRight = it.replace("\n", "").replace("\r", "") },
                                    singleLine = true,
                                    keyboardOptions = KeyboardOptions(imeAction = ImeAction.Done),
                                    keyboardActions = KeyboardActions(onDone = { saveInlineEdit() }),
                                    modifier = Modifier.weight(1f).testTag("speech-correction-edit-right"),
                                )
                                IconButton(
                                    enabled = validEdit,
                                    onClick = ::saveInlineEdit,
                                    modifier = Modifier.size(36.dp).testTag("speech-correction-inline-save"),
                                ) {
                                    Icon(
                                        imageVector = Icons.Default.Check,
                                        contentDescription = "保存",
                                        tint = if (validEdit) scheme.primary else scheme.onSurfaceVariant,
                                    )
                                }
                                IconButton(
                                    onClick = {
                                        editingKey = null
                                        focusManager.clearFocus()
                                    },
                                    modifier = Modifier.size(36.dp).testTag("speech-correction-inline-cancel"),
                                ) {
                                    Icon(
                                        imageVector = Icons.Default.Close,
                                        contentDescription = "取消",
                                        tint = scheme.onSurfaceVariant,
                                    )
                                }
                            }
                        } else {
                            Row(
                                modifier = Modifier
                                    .testTag("speech-correction-row:$index")
                                    .fillMaxWidth()
                                    .heightIn(min = 56.dp)
                                    .combinedClickable(
                                        onClick = { startInlineEdit(item.wrong) },
                                        onLongClick = { startInlineEdit(item.wrong) },
                                    )
                                    .padding(start = 16.dp, end = 6.dp, top = 10.dp, bottom = 10.dp),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                RawText(
                                    text = item.wrong,
                                    style = MaterialTheme.typography.bodyLarge,
                                    color = scheme.onSurface,
                                    maxLines = 2,
                                    overflow = TextOverflow.Ellipsis,
                                    modifier = Modifier.weight(1f),
                                )
                                Text(
                                    text = "→",
                                    style = MaterialTheme.typography.bodyMedium,
                                    color = scheme.onSurfaceVariant,
                                    modifier = Modifier.width(24.dp),
                                )
                                RawText(
                                    text = item.right,
                                    style = MaterialTheme.typography.bodyLarge,
                                    fontWeight = FontWeight.Medium,
                                    color = scheme.primary,
                                    maxLines = 2,
                                    overflow = TextOverflow.Ellipsis,
                                    modifier = Modifier.weight(1f),
                                )
                                IconButton(
                                    onClick = { startInlineEdit(item.wrong) },
                                    modifier = Modifier.size(36.dp).testTag("speech-correction-edit:$index"),
                                ) {
                                    Icon(
                                        imageVector = Icons.Outlined.Edit,
                                        contentDescription = "编辑",
                                        tint = scheme.onSurfaceVariant,
                                        modifier = Modifier.size(18.dp),
                                    )
                                }
                                IconButton(
                                    onClick = {
                                        if (editingKey == item.wrong) editingKey = null
                                        val next = entries.filterNot { it.wrong == item.wrong }
                                        persist(next)
                                    },
                                    modifier = Modifier.size(36.dp).testTag("speech-correction-delete:$index"),
                                ) {
                                    Icon(
                                        imageVector = Icons.Default.Close,
                                        contentDescription = "删除",
                                        tint = scheme.onSurfaceVariant,
                                        modifier = Modifier.size(18.dp),
                                    )
                                }
                            }
                        }
                    }
                }
            }
        }

        SettingsNote("英文错词按整词匹配且不区分大小写；中文按字面替换，不会对已替换的文字连环套用。")
    }

    if (batchDialogOpen) {
        var batchText by remember { mutableStateOf("") }
        AlertDialog(
            onDismissRequest = { batchDialogOpen = false },
            title = { Text("批量导入纠错条目") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(
                        text = "每行一条，用空格或 -> 分隔错词与正确写法，导入后会合并到现有列表中。",
                        style = MaterialTheme.typography.bodySmall,
                        color = scheme.onSurfaceVariant,
                    )
                    OutlinedTextField(
                        value = batchText,
                        onValueChange = { batchText = it },
                        placeholder = { Text("熊本大雪 熊本大学\n塞伯朋克 赛博朋克") },
                        minLines = 4,
                        maxLines = 8,
                        modifier = Modifier.fillMaxWidth().testTag("speech-correction-batch-input"),
                    )
                }
            },
            dismissButton = {
                TextButton(onClick = { batchDialogOpen = false }) { Text("取消") }
            },
            confirmButton = {
                val parsed = parseVoiceCorrectionEntries(batchText)
                TextButton(
                    enabled = parsed.isNotEmpty(),
                    onClick = {
                        if (!enabled) {
                            enabled = true
                            SettingsPreferences.setSttCorrections(context, true)
                        }
                        persist(entries + parsed)
                        batchDialogOpen = false
                    },
                    modifier = Modifier.testTag("speech-correction-batch-confirm"),
                ) {
                    Text("导入")
                }
            },
        )
    }
}
