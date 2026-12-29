package com.kingzcheung.xime.viewmodel

import android.app.Application
import android.net.Uri
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.kingzcheung.xime.rime.RimeConfigHelper
import com.kingzcheung.xime.settings.CellDictionaryManager
import com.kingzcheung.xime.settings.CellDictionaryOffer
import com.kingzcheung.xime.settings.CellDictionaryState
import com.kingzcheung.xime.settings.CellWordAutoUpdate
import com.kingzcheung.xime.settings.DictionaryExport
import com.kingzcheung.xime.settings.DictionaryExportSources
import com.kingzcheung.xime.settings.DictionarySubscription
import com.kingzcheung.xime.settings.DictionarySubscriptionConfig
import com.kingzcheung.xime.settings.DictionarySubscriptionProgress
import com.kingzcheung.xime.settings.DictionarySubscriptionStore
import com.kingzcheung.xime.settings.DictionarySubscriptions
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

data class CellDictionaryUiState(
    val dictionaries: CellDictionaryState = CellDictionaryState(),
    val busy: Boolean = true,
    val message: String? = null,
    val error: Boolean = false,
    val autoUpdate: Boolean = true,
    val progress: Float? = null,
    val canCancel: Boolean = false,
)

class CellDictionaryViewModel(application: Application) : AndroidViewModel(application) {
    private val context = application.applicationContext
    private val store = CellDictionaryManager.store(context)
    private val state = MutableStateFlow(CellDictionaryUiState())
    val uiState = state.asStateFlow()
    private val writes = Mutex()
    private var operation: Job? = null

    init {
        state.update { it.copy(autoUpdate = CellWordAutoUpdate.isEnabled(context)) }
        viewModelScope.launch {
            store.revision.drop(1).collectLatest {
                val current = withContext(Dispatchers.IO) { runCatching { store.read() }.getOrNull() }
                if (current != null) state.update { it.copy(dictionaries = current) }
            }
        }
        work("读取词库…", initially = true) { null }
    }

    fun setAutoUpdate(enabled: Boolean) {
        if (enabled && !CellDictionaryManager.canDownload(context)) {
            state.update { it.copy(autoUpdate = false, message = CellDictionaryManager.NETWORK_UNAVAILABLE, error = true) }
            return
        }
        CellWordAutoUpdate.setEnabled(context, enabled)
        state.update { it.copy(autoUpdate = enabled) }
    }

    /** 开关的保存排队写，下载、导入、应用等等它们写完再读，读到的一定是最后拨的样子。 */
    private fun work(message: String, initially: Boolean = false, cancellable: Boolean = false, action: suspend () -> String?) {
        if (state.value.busy && !initially) return
        state.update { it.copy(busy = true, message = message, error = false, progress = null, canCancel = cancellable) }
        operation = viewModelScope.launch {
            try {
                val result = withContext(Dispatchers.IO) { writes.withLock { action() to store.read() } }
                state.update { it.copy(dictionaries = result.second, message = result.first, error = false) }
            } catch (cancelled: CancellationException) {
                state.update { it.copy(message = "已取消", error = false) }
                throw cancelled
            } catch (error: Exception) {
                val current = withContext(Dispatchers.IO) { runCatching { store.read() }.getOrNull() }
                state.update { it.copy(dictionaries = current ?: it.dictionaries,
                    message = error.message ?: "操作失败，请重试", error = true) }
            } finally { state.update { it.copy(busy = false, progress = null, canCancel = false) } }
        }
    }

    fun cancelOperation() { if (state.value.canCancel) operation?.cancel() }

    fun download(offer: CellDictionaryOffer) = work("正在下载 ${offer.name}…") {
        val installed = store.install(CellDictionaryManager.download(context, offer), offer)
        store.select(installed.id, true)
        "已下载，点「应用更改」后生效"
    }

    fun import(uri: Uri) = work("正在导入词库…") {
        // 没写拼音的词按这台手机上的内置词库注音（1.16）；还没部署过词库时照旧跳过。
        val annotator = com.kingzcheung.xime.settings.PinyinAnnotation.fromRimeDir(
            com.kingzcheung.xime.settings.SchemaManager.getRimeDir(context))
        val entry = requireNotNull(context.contentResolver.openInputStream(uri)) { "无法打开文件" }
            .use { store.installFile(it, annotator) }
        store.select(entry.id, true)
        val skipped = buildString {
            if (entry.annotated > 0) append("，其中 ${entry.annotated} 个没写拼音，按内置词库注上")
            if (entry.known > 0) append("，${entry.known} 个单字内置词库里已有")
            if (entry.skipped > 0) append("，跳过 ${entry.skipped} 行（读不出拼音）")
        }
        val total = entry.count + entry.english + entry.stroke + entry.mixed
        // 笔画词库的词（「词 笔画编码」）只给笔画输入用，拼音打不出来，说清楚（11-19）。
        if (entry.stroke > 0) "已导入「${entry.name}」$total 个词$skipped，其中 ${entry.stroke} 个笔画编码的词只给笔画输入用，点「应用更改」后生效"
        else "已导入「${entry.name}」$total 个词$skipped，点「应用更改」后生效"
    }

    /** 导出词库：[source] 为 null 时是当前方案学到的词，否则是这个导入的词库；写进用户选好的 [uri]。 */
    fun export(uri: Uri, source: String?, format: DictionaryExport.Format) = work("正在导出词库…") {
        val (name, words) = if (source == null) "我学到的词" to DictionaryExportSources.userWords(context)
        else (store.read().installed.firstOrNull { it.id == source }?.name ?: "导入的词库") to
            DictionaryExportSources.packWords(store, source)
        require(words.isNotEmpty()) { "没有可导出的词" }
        val result = DictionaryExport.write(format, name, words)
        require(result.written > 0) {
            if (words.any { it.code.isBlank() } && !DictionaryExport.keepsEnglish(format))
                "没有能导出的词：英文词请导出成「文本」或「Rime 词典」"
            else "没有能导出的词：只导出两个字以上、带拼音的词"
        }
        requireNotNull(context.contentResolver.openOutputStream(uri, "wt")) { "无法写入文件" }.use { it.write(result.bytes) }
        val skipped = if (result.skipped > 0) "，跳过 ${result.skipped} 条（单字、整句或拼音对不上）" else ""
        "已导出 ${result.written} 个词$skipped"
    }

    /**
     * 拨开关只记下选择：页面立刻按新选择显示，后台写入，不进忙碌状态、不出「保存…」提示。
     * 以前每拨一下都插一行进度条和提示再删掉、英文候选开关下多一行「正在处理词库」，整页跟着上下跳。
     */
    private fun saveChoice(change: (CellDictionaryState) -> CellDictionaryState, write: () -> Unit) {
        if (state.value.busy) return
        state.update { it.copy(dictionaries = change(it.dictionaries)) }
        viewModelScope.launch {
            try {
                withContext(Dispatchers.IO) { writes.withLock { write() } }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                val actual = runCatching { withContext(Dispatchers.IO) { store.read() } }.getOrNull()
                state.update { it.copy(dictionaries = actual ?: it.dictionaries,
                    message = error.message ?: "保存失败，请重试", error = true) }
            }
        }
    }

    fun select(id: String, selected: Boolean) = saveChoice(
        { it.copy(selected = if (selected) it.selected + id else it.selected - id) }) { store.select(id, selected) }

    fun selectEnglish(selected: Boolean) = saveChoice({ it.copy(selectedEnglish = selected) }) {
        store.selectEnglish(selected)
    }

    private fun subscriptionProgress(progress: DictionarySubscriptionProgress) {
        state.update { it.copy(message = if (progress.parsing) "正在导入 ${progress.name}…" else "正在下载 ${progress.name}…",
            progress = if (!progress.parsing && progress.total > 0)
                (progress.downloaded.toFloat() / progress.total).coerceIn(0f, 1f) else null) }
    }

    fun saveSubscription(id: String?, config: DictionarySubscriptionConfig) = work("正在保存来源…", cancellable = true) {
        val sources = DictionarySubscriptionStore(store)
        val previous = store.read().subscriptions.find { it.id == id }
        val sourceId = if (id == null) sources.add(config.name, config.url, config.kind,
            config.autoUpdate, config.intervalHours).id else {
            sources.edit(id, config.name, config.url, config.kind, config.autoUpdate, config.intervalHours)
            id
        }
        if (previous == null || previous.url != config.url || previous.kind != config.kind) {
            DictionarySubscriptions.refresh(context, sourceId,
                selectNew = id == null && config.kind == DictionarySubscription.FILE, progress = ::subscriptionProgress)
            if (store.read().pending) "来源已保存，点「应用更改」后生效" else "来源已保存"
        } else "来源已保存"
    }

    fun refreshSubscription(id: String, key: String? = null) = work("正在检查来源更新…", cancellable = true) {
        val result = DictionarySubscriptions.refresh(context, id, key, selectNew = key != null, progress = ::subscriptionProgress)
        if (store.read().pending) "词库已下载，点「应用更改」后生效"
        else if (result.changed) "来源已更新" else "来源已是最新"
    }

    fun removeSubscription(id: String) = work("正在移除来源…") {
        DictionarySubscriptionStore(store).remove(id)
        "已移除来源，已下载的词库保留在本地"
    }

    fun selectSubscription(id: String, key: String, selected: Boolean) = saveChoice({ current ->
        val dictionary = current.subscriptions.find { it.id == id }?.entries?.find { it.key == key }?.dictionaryId
        if (dictionary.isNullOrBlank()) current else current.copy(selected =
            if (selected) current.selected + dictionary else current.selected - dictionary)
    }) { DictionarySubscriptionStore(store).select(id, key, selected) }

    fun checkWordUpdates() = work("正在检查词库更新…") {
        if (CellDictionaryManager.checkWordUpdates(context)) "词库更新已下载，点「应用更改」后生效"
        else if (store.read().pending) "没有更新的词表，已有更改尚未应用"
        else "词库已是最新"
    }

    fun remove(id: String) = work("删除词库…") {
        store.remove(id)
        "已删除"
    }

    fun apply() = work("正在应用词库，输入法会短暂暂停…") {
        RimeConfigHelper.applyCellDictionaries(context)
        "词库更改已生效"
    }
}
