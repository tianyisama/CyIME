package com.kingzcheung.xime.settings

import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.MessageDigest
import java.util.UUID

internal class SubscriptionChanged : IllegalStateException("来源已修改，请重新检查更新")

internal data class StagedSubscribedDictionary(
    val key: String,
    val entry: InstalledCellDictionary,
    val dictionary: File,
    val english: File?,
    val stroke: File?,
    val mixed: File? = null,
)

/** Subscription identity is stable; installed versions remain ordinary immutable local_* dictionaries. */
internal class DictionarySubscriptionStore(val cells: CellDictionaryStore) {
    fun add(name: String, url: String, kind: String, autoUpdate: Boolean = true, intervalHours: Int = 24): DictionarySubscription {
        val source = DictionarySubscription(UUID.randomUUID().toString().replace("-", ""), name.trim(),
            DictionarySourceCatalog.url(url), kind, autoUpdate, intervalHours)
        validate(source)
        cells.updateState {
            require(it.subscriptions.none { old -> old.url == source.url && old.kind == source.kind }) { "此来源已添加" }
            it.copy(subscriptions = it.subscriptions + source)
        }
        return source
    }

    fun edit(id: String, name: String, url: String, kind: String, autoUpdate: Boolean, intervalHours: Int) {
        cells.updateState { state ->
            val old = state.subscriptions.find { it.id == id } ?: throw SubscriptionChanged()
            val changed = old.copy(name = name.trim(), url = DictionarySourceCatalog.url(url), kind = kind,
                autoUpdate = autoUpdate, intervalHours = intervalHours, generation = old.generation + 1,
                etag = "", lastModified = "", lastAttemptAt = 0, lastSuccessAt = 0, error = "")
            validate(changed)
            require(state.subscriptions.none { it.id != id && it.url == changed.url && it.kind == changed.kind }) { "此来源已添加" }
            state.copy(subscriptions = state.subscriptions.map { if (it.id == id) changed else it })
        }
    }

    private fun validate(source: DictionarySubscription) {
        require(source.kind in listOf(DictionarySubscription.FILE, DictionarySubscription.MANIFEST)) { "未知来源类型" }
        require(source.name.length <= 128 && source.intervalHours in 1..720) { "来源名称或更新间隔有误" }
    }

    fun select(sourceId: String, key: String, selected: Boolean) {
        cells.updateState { state ->
            val entry = state.subscriptions.find { it.id == sourceId }?.entries?.find { it.key == key }
                ?: throw SubscriptionChanged()
            require(entry.dictionaryId.isNotBlank()) { "请先获取词库" }
            state.copy(selected = if (selected) state.selected + entry.dictionaryId else state.selected - entry.dictionaryId)
        }
    }

    fun remove(id: String) {
        val retired = mutableSetOf<String>()
        cells.updateState { state ->
            val old = state.subscriptions.find { it.id == id } ?: return@updateState state
            // Unsubscribe keeps the current dictionaries as local imports, but discards unapplied replacements.
            val remaining = state.copy(subscriptions = state.subscriptions.filterNot { it.id == id })
            retired += old.entries.map { it.pendingDictionaryId }.filter { it.isNotBlank() }
            retired.removeAll(remaining.selected + remaining.applied + remaining.subscriptionDictionaryIds())
            remaining.copy(installed = remaining.installed.filterNot { it.id in retired })
        }
        cells.deleteUnusedFiles(retired)
    }

    fun begin(id: String, now: Long): DictionarySubscription {
        val state = cells.updateState { state ->
            require(state.subscriptions.any { it.id == id }) { "来源已移除" }
            state.copy(subscriptions = state.subscriptions.map { if (it.id == id) it.copy(lastAttemptAt = now, error = "") else it })
        }
        return state.subscriptions.first { it.id == id }
    }

    fun failed(source: DictionarySubscription, message: String) {
        cells.updateState { state -> state.copy(subscriptions = state.subscriptions.map {
            if (it.id == source.id && it.generation == source.generation) it.copy(error = message.take(300)) else it
        }) }
    }

    fun publish(source: DictionarySubscription, title: String, entries: List<SubscribedDictionary>,
        versions: List<StagedSubscribedDictionary>, etag: String, lastModified: String, now: Long,
        selectNew: Boolean): Boolean {
        val created = mutableListOf<File>()
        val retired = mutableSetOf<String>()
        var changed = false
        try {
            cells.updateState { state ->
                val current = state.subscriptions.find { it.id == source.id }
                    ?.takeIf { it.generation == source.generation } ?: throw SubscriptionChanged()
                val staged = versions.associateBy { it.key }
                val old = current.entries.associateBy { it.key }
                var selected = state.selected
                val published = entries.map { incoming ->
                    val previous = old[incoming.key]
                    val version = staged[incoming.key]
                    if (version == null) incoming.copy(dictionaryId = previous?.dictionaryId.orEmpty(),
                        pendingDictionaryId = previous?.pendingDictionaryId.orEmpty())
                    else {
                        installFile(version.dictionary, cells.dictionaryFile(version.entry.id), created)
                        version.english?.let { installFile(it, File(cells.directory, "cell_${version.entry.id}.en.txt"), created) }
                        version.stroke?.let { installFile(it, cells.strokeWordsFile(version.entry.id), created) }
                        version.mixed?.let { installFile(it, cells.mixedWordsFile(version.entry.id), created) }
                        val bound = previous?.dictionaryId.orEmpty()
                        if (previous != null && previous.pendingDictionaryId != version.entry.id)
                            retired += previous.pendingDictionaryId
                        when {
                            bound.isBlank() -> {
                                if (selectNew) selected = selected + version.entry.id
                                changed = true
                                incoming.copy(dictionaryId = version.entry.id)
                            }
                            bound == version.entry.id -> incoming.copy(dictionaryId = bound)
                            bound !in state.selected && bound !in state.applied -> {
                                retired += bound
                                changed = true
                                incoming.copy(dictionaryId = version.entry.id)
                            }
                            else -> {
                                changed = true
                                incoming.copy(dictionaryId = bound, pendingDictionaryId = version.entry.id)
                            }
                        }
                    }
                }.toMutableList()
                val keys = published.mapTo(hashSetOf()) { it.key }
                current.entries.filter { it.key !in keys && it.dictionaryId.isNotBlank() }
                    .forEach { published += it.copy(available = false) }
                val next = current.copy(name = current.name.ifBlank { title.take(128) }, entries = published,
                    etag = etag, lastModified = lastModified, lastSuccessAt = maxOf(now, current.lastAttemptAt), error = "")
                val sources = state.subscriptions.map { if (it.id == source.id) next else it }
                val combined = state.copy(selected = selected, subscriptions = sources)
                retired.remove("")
                retired.removeAll(combined.selected + combined.applied + combined.subscriptionDictionaryIds())
                val installed = state.installed.filterNot { it.id in retired || versions.any { version -> version.entry.id == it.id } } +
                    versions.map { it.entry }
                combined.copy(installed = installed)
            }
        } catch (error: Exception) {
            // Files are immutable and not referenced until state.json is atomically replaced.
            val referenced = cells.read().installed.mapTo(hashSetOf()) { it.id }
            created.filter { file -> referenced.none { file.name.startsWith("cell_$it.") } }.forEach { it.delete() }
            throw error
        }
        cells.deleteUnusedFiles(retired)
        return changed
    }

    private fun installFile(source: File, target: File, created: MutableList<File>) {
        if (target.isFile) {
            require(source.length() == target.length() && fileHash(source) == fileHash(target)) { "本地词库缓存损坏" }
            return
        }
        target.parentFile?.mkdirs()
        Files.move(source.toPath(), target.toPath(), StandardCopyOption.ATOMIC_MOVE)
        created += target
    }

    companion object {
        internal fun fileHash(file: File): String {
            val hash = MessageDigest.getInstance("SHA-256")
            file.inputStream().use { input ->
                val buffer = ByteArray(1 shl 16)
                while (true) { val count = input.read(buffer); if (count < 0) break; hash.update(buffer, 0, count) }
            }
            return hash.digest().joinToString("") { "%02x".format(it) }
        }
    }
}
