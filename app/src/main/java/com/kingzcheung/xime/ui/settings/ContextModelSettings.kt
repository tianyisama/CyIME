package com.kingzcheung.xime.ui.settings

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.Alignment
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import com.kingzcheung.xime.model.*
import com.kingzcheung.xime.ui.i18n.Text
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

@Composable
internal fun ContextModelSettings() {
    val context = LocalContext.current
    var selected by remember { mutableStateOf(ContextPrediction.selected(context)) }
    val revision by ModelManager.installedRevision.collectAsState()
    val downloads by ModelManager.downloadStates.collectAsState()
    val status by ContextPrediction.status.collectAsState()
    var ready by remember { mutableStateOf(emptySet<String>()) }
    LaunchedEffect(revision, downloads) {
        ready = withContext(Dispatchers.IO) {
            ContextModelCatalog.models.filter { ModelManager.isModelReady(context, it.id) }.map { it.id }.toSet()
        }
    }
    SettingsSection(title = "前文预测") {
        Column(Modifier.selectableGroup()) {
            (listOf(ContextPrediction.NATIVE to "原生排序", ContextPrediction.SMART to "智能组合") + ContextModelCatalog.models.map { it.id to it.name })
                .forEachIndexed { index, (id, name) ->
                    val smart = id == ContextPrediction.SMART
                    val asset = if (smart) ContextModelCatalog.LIGHT else id
                    val available = id == ContextPrediction.NATIVE || asset in ready
                    if (index > 0) HorizontalDivider(Modifier.padding(horizontal = 16.dp))
                    Row(Modifier.fillMaxWidth().heightIn(min = 56.dp)
                        .testTag("context-model-$id")
                        .selectable(selected == id, enabled = available, role = Role.RadioButton) {
                            selected = id
                            ContextPrediction.select(context, id)
                        }.padding(start = 12.dp, end = 16.dp), verticalAlignment = Alignment.CenterVertically) {
                        RadioButton(selected == id, onClick = null, enabled = available)
                        Column(Modifier.weight(1f).padding(start = 8.dp, top = 10.dp, bottom = 10.dp)) {
                            Text(name)
                            if (smart) {
                                val kind = if (ContextModelCatalog.STANDARD in ready) "标准前文模型" else "轻量前文模型"
                                Text("整句用原生排序，单字、简拼和未打完的拼音用$kind",
                                    style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                            }
                        }
                        if (!available) {
                            when (val state = downloads[asset]) {
                                is ModelDownloadState.Downloading -> CircularProgressIndicator(
                                    progress = { state.progress }, modifier = Modifier.size(24.dp), strokeWidth = 2.dp)
                                else -> TextButton(onClick = {
                                    ModelManager.getModel(asset)?.let { ModelManager.downloadModelInBackground(context, it) }
                                }) { Text(if (state is ModelDownloadState.Error) "重试" else "获取") }
                            }
                        }
                    }
                    (downloads[id] as? ModelDownloadState.Error)?.let { error ->
                        Text(error.message, Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
                            color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
                    }
                }
            if (status.isNotEmpty()) Text(status, Modifier.padding(16.dp), style = MaterialTheme.typography.bodySmall)
        }
    }
}
