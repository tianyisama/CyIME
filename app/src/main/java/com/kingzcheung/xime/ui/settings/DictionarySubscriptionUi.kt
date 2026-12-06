package com.kingzcheung.xime.ui.settings

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ExpandLess
import androidx.compose.material.icons.filled.ExpandMore
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.kingzcheung.xime.settings.DictionarySourceCatalog
import com.kingzcheung.xime.settings.DictionarySubscription
import com.kingzcheung.xime.settings.DictionarySubscriptionConfig
import com.kingzcheung.xime.settings.SubscribedDictionary
import com.kingzcheung.xime.ui.i18n.Text
import com.kingzcheung.xime.viewmodel.CellDictionaryUiState
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

internal fun LazyListScope.dictionarySubscriptionRows(
    state: CellDictionaryUiState,
    query: String,
    expanded: Set<String>,
    onExpand: (String) -> Unit,
    onEdit: (DictionarySubscription) -> Unit,
    onRemove: (DictionarySubscription) -> Unit,
    onRefresh: (String, String?) -> Unit,
    onSelect: (String, String, Boolean) -> Unit,
) {
    val installed = state.dictionaries.installed.associateBy { it.id }
    val sources = state.dictionaries.subscriptions.filter { source ->
        query.isBlank() || source.name.contains(query, true) || source.url.contains(query, true) ||
            source.entries.any { it.name.contains(query, true) }
    }
    if (sources.isEmpty()) return
    item(key = "subscription-header") { SettingsGroupTitle("订阅来源", Modifier.padding(top = 8.dp)) }
    sources.forEachIndexed { index, source ->
        val file = source.kind == DictionarySubscription.FILE
        val entry = if (file) source.entries.firstOrNull() else null
        val opened = source.id in expanded || query.isNotBlank()
        item(key = "subscription-${source.id}") {
            SettingsGroupRow(index, sources.size) {
                SubscriptionRow(source.name.ifBlank { source.url.toHttpUrlOrNull()?.host.orEmpty() },
                    subscriptionSummary(source, entry, installed[entry?.latestId]?.let { it.count + it.english + it.stroke }, state.message),
                    state.busy, source.id, if (file) entry else null,
                    selected = entry?.dictionaryId in state.dictionaries.selected,
                    onSelect = { onSelect(source.id, "file", it) },
                    onGet = { onRefresh(source.id, "file") },
                    onOpen = if (file) ({ onEdit(source) }) else ({ onExpand(source.id) }),
                    expanded = if (file) null else opened,
                    onRefresh = { onRefresh(source.id, null) }, onEdit = { onEdit(source) }, onRemove = { onRemove(source) })
            }
        }
        if (!file && opened) {
            val entries = source.entries.filter { it.available || it.dictionaryId.isNotBlank() }.filter {
                query.isBlank() || source.name.contains(query, true) || source.url.contains(query, true) || it.name.contains(query, true)
            }
            items(entries, key = { "subscription-${source.id}-${it.key}" }) { child ->
                val record = installed[child.latestId]
                ListItem(headlineContent = { Text(child.name, maxLines = 1, overflow = TextOverflow.Ellipsis) },
                    supportingContent = {
                        Text(when {
                            !child.available -> "来源已移除，已下载词库保留"
                            child.pendingDictionaryId.isNotBlank() -> "更新待应用"
                            record != null -> "${record.count + record.english + record.stroke} 个词"
                            else -> "未获取"
                        }, style = MaterialTheme.typography.bodySmall)
                    }, trailingContent = {
                        if (child.dictionaryId.isNotBlank()) Switch(child.dictionaryId in state.dictionaries.selected,
                            { onSelect(source.id, child.key, it) }, enabled = !state.busy,
                            modifier = Modifier.semantics { contentDescription = "启用 ${child.name}" })
                        else TextButton(onClick = { onRefresh(source.id, child.key) }, enabled = !state.busy) { Text("获取") }
                    }, modifier = Modifier.padding(start = 12.dp).testTag("subscription-entry-${child.key}"),
                    colors = ListItemDefaults.colors(containerColor = Color.Transparent))
            }
        }
    }
}

private fun subscriptionSummary(source: DictionarySubscription, entry: SubscribedDictionary?, count: Int?, message: String?): String = when {
    source.error.isNotBlank() && source.error != message -> source.error
    entry?.pendingDictionaryId?.isNotBlank() == true -> "更新待应用"
    count != null -> "$count 个词 · ${source.url.toHttpUrlOrNull()?.host.orEmpty()}"
    source.kind == DictionarySubscription.MANIFEST -> "${source.entries.count { it.available }} 个词库"
    else -> "未获取"
}

@Composable
private fun SubscriptionRow(name: String, summary: String, busy: Boolean, id: String, entry: SubscribedDictionary?,
    selected: Boolean, onSelect: (Boolean) -> Unit, onGet: () -> Unit, onOpen: () -> Unit, expanded: Boolean?,
    onRefresh: () -> Unit, onEdit: () -> Unit, onRemove: () -> Unit) {
    var menu by remember { mutableStateOf(false) }
    ListItem(headlineContent = { Text(name, maxLines = 1, overflow = TextOverflow.Ellipsis) },
        supportingContent = { Text(summary, maxLines = 2, overflow = TextOverflow.Ellipsis) },
        trailingContent = {
            Row(verticalAlignment = Alignment.CenterVertically) {
                when {
                    expanded != null -> Icon(if (expanded) Icons.Default.ExpandLess else Icons.Default.ExpandMore, null)
                    entry?.dictionaryId?.isNotBlank() == true -> Switch(selected, onSelect, enabled = !busy,
                        modifier = Modifier.semantics { contentDescription = "启用 $name" })
                    else -> TextButton(onClick = onGet, enabled = !busy) { Text("获取") }
                }
                Box {
                    IconButton(onClick = { menu = true }, enabled = !busy) { Icon(Icons.Default.MoreVert, "$name 来源操作") }
                    DropdownMenu(menu, { menu = false }) {
                        DropdownMenuItem(text = { Text("检查更新") }, onClick = { menu = false; onRefresh() })
                        DropdownMenuItem(text = { Text("编辑来源") }, onClick = { menu = false; onEdit() })
                        DropdownMenuItem(text = { Text("移除来源") }, onClick = { menu = false; onRemove() })
                    }
                }
            }
        }, modifier = Modifier.clickable(enabled = !busy, onClick = onOpen).testTag("subscription-$id"),
        colors = ListItemDefaults.colors(containerColor = Color.Transparent))
}

@Composable
internal fun DictionarySubscriptionDialog(source: DictionarySubscription?, onDismiss: () -> Unit,
    onSave: (DictionarySubscriptionConfig) -> Unit) {
    var name by rememberSaveable(source?.id) { mutableStateOf(source?.name.orEmpty()) }
    var url by rememberSaveable(source?.id) { mutableStateOf(source?.url.orEmpty()) }
    var kind by rememberSaveable(source?.id) { mutableStateOf(source?.kind ?: DictionarySubscription.FILE) }
    var automatic by rememberSaveable(source?.id) { mutableStateOf(source?.autoUpdate ?: true) }
    var interval by rememberSaveable(source?.id) { mutableIntStateOf(source?.intervalHours ?: 24) }
    var error by remember { mutableStateOf<String?>(null) }
    var typeMenu by remember { mutableStateOf(false) }
    var intervalMenu by remember { mutableStateOf(false) }
    AlertDialog(onDismissRequest = onDismiss, title = { Text(if (source == null) "添加词库来源" else "编辑词库来源") },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                OutlinedTextField(name, { name = it }, label = { Text("名称（可选）") }, singleLine = true,
                    modifier = Modifier.fillMaxWidth().testTag("subscription-name"))
                OutlinedTextField(url, { url = it; error = null }, label = { Text("HTTPS 链接") }, maxLines = 3,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri), isError = error != null,
                    modifier = Modifier.fillMaxWidth().testTag("subscription-url"))
                error?.let { Text(it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall) }
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text("类型", modifier = Modifier.weight(1f))
                    Box {
                        TextButton(onClick = { typeMenu = true }) { Text(if (kind == DictionarySubscription.FILE) "文件直链" else "词库清单") }
                        DropdownMenu(typeMenu, { typeMenu = false }) {
                            listOf(DictionarySubscription.FILE to "文件直链", DictionarySubscription.MANIFEST to "词库清单").forEach { (value, label) ->
                                DropdownMenuItem(text = { Text(label) }, onClick = { kind = value; typeMenu = false })
                            }
                        }
                    }
                }
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text("自动更新", modifier = Modifier.weight(1f))
                    Switch(automatic, { automatic = it }, modifier = Modifier.semantics { contentDescription = "来源自动更新" })
                }
                if (automatic) Row(verticalAlignment = Alignment.CenterVertically) {
                    Text("更新间隔", modifier = Modifier.weight(1f))
                    Box {
                        TextButton(onClick = { intervalMenu = true }) { Text(if (interval == 168) "每周" else "$interval 小时") }
                        DropdownMenu(intervalMenu, { intervalMenu = false }) {
                            listOf(6, 24, 168).forEach { hours -> DropdownMenuItem(
                                text = { Text(if (hours == 168) "每周" else "$hours 小时") },
                                onClick = { interval = hours; intervalMenu = false }) }
                        }
                    }
                }
                Text(if (kind == DictionarySubscription.FILE)
                    "支持 Rime YAML、TXT、SCEL、JSON、DCTX 和 Gboard ZIP 词库。"
                else "支持 JSON / YAML 格式的 CyIME 词库清单。",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.testTag("subscription-format-hint"))
            }
        }, confirmButton = {
            TextButton(onClick = {
                runCatching { DictionarySourceCatalog.url(url) }.onSuccess { canonical ->
                    if (name.length > 128) error = "来源名称过长"
                    else onSave(DictionarySubscriptionConfig(name.trim(), canonical, kind, automatic, interval))
                }.onFailure { error = it.message ?: "链接有误" }
            }, modifier = Modifier.testTag("subscription-save")) { Text(if (source == null) "添加" else "保存") }
        }, dismissButton = { TextButton(onClick = onDismiss) { Text("取消") } })
}
