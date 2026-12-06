package com.kingzcheung.xime.settings

import com.charleskorn.kaml.Yaml
import com.charleskorn.kaml.YamlConfiguration
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

data class DictionarySubscriptionConfig(
    val name: String,
    val url: String,
    val kind: String = DictionarySubscription.FILE,
    val autoUpdate: Boolean = true,
    val intervalHours: Int = 24,
)

@Serializable
data class DictionarySubscription(
    val id: String,
    val name: String,
    val url: String,
    val kind: String = FILE,
    val autoUpdate: Boolean = true,
    val intervalHours: Int = 24,
    val generation: Long = 0,
    val lastAttemptAt: Long = 0,
    val lastSuccessAt: Long = 0,
    val error: String = "",
    val etag: String = "",
    val lastModified: String = "",
    val entries: List<SubscribedDictionary> = emptyList(),
) {
    companion object {
        const val FILE = "file"
        const val MANIFEST = "manifest"
        const val RETRY_MS = 6L * 60 * 60 * 1000
    }

    fun due(now: Long): Boolean {
        if (lastAttemptAt == 0L || now < lastAttemptAt) return true
        val interval = intervalHours.coerceIn(1, 720) * 60L * 60 * 1000
        val delay = if (error.isNotBlank() || lastAttemptAt > lastSuccessAt) minOf(interval, RETRY_MS) else interval
        return now - lastAttemptAt >= delay
    }
}

@Serializable
data class SubscribedDictionary(
    val key: String,
    val name: String,
    val url: String,
    val sha256: String = "",
    val version: String = "",
    val dictionaryId: String = "",
    val pendingDictionaryId: String = "",
    val etag: String = "",
    val lastModified: String = "",
    val available: Boolean = true,
    val conversionVersion: Int = 1,
) {
    val latestId: String get() = pendingDictionaryId.ifBlank { dictionaryId }
}

@Serializable
internal data class DictionarySourceManifest(
    val format: String,
    val name: String = "",
    val dictionaries: List<DictionarySourceFile>,
)

@Serializable
internal data class DictionarySourceFile(
    val id: String,
    val name: String,
    val url: String,
    val sha256: String = "",
    val version: String = "",
)

internal object DictionarySourceCatalog {
    const val FORMAT = "cyime.dictionary-source.v1"
    const val MAX_BYTES = 512 * 1024
    private val json = Json { ignoreUnknownKeys = true }
    private val yaml = Yaml(configuration = YamlConfiguration(strictMode = false))

    fun url(value: String, base: String? = null): String {
        val parsed = if (base == null) value.trim().toHttpUrlOrNull()
            else base.toHttpUrlOrNull()?.resolve(value.trim())
        require(parsed != null && parsed.isHttps && parsed.username.isEmpty() && parsed.password.isEmpty()) {
            "请输入 HTTPS 词库链接"
        }
        return parsed.newBuilder().fragment(null).build().toString()
    }

    fun parse(bytes: ByteArray, base: String): DictionarySourceManifest {
        require(bytes.size <= MAX_BYTES) { "词库清单超过 512 KiB" }
        val text = bytes.decodeToString(throwOnInvalidSequence = true).removePrefix("\uFEFF")
        val result = try {
            if (text.trimStart().startsWith('{')) json.decodeFromString<DictionarySourceManifest>(text)
            else yaml.decodeFromString(DictionarySourceManifest.serializer(), text)
        } catch (error: Exception) {
            throw IllegalArgumentException("词库清单格式有误", error)
        }
        require(result.format == FORMAT) { "不支持此词库清单版本" }
        require(result.name.length <= 128 && result.dictionaries.size <= 128) { "词库清单名称或数量有误" }
        require(result.dictionaries.map { it.id }.distinct().size == result.dictionaries.size) { "词库清单有重复标识" }
        return result.copy(dictionaries = result.dictionaries.map { item ->
            require(item.id.matches(Regex("[a-zA-Z0-9][a-zA-Z0-9_.-]{0,63}")) &&
                item.name.isNotBlank() && item.name.length <= 128 && item.version.length <= 128) { "词库清单条目有误" }
            require(item.sha256.isEmpty() || item.sha256.matches(Regex("[a-fA-F0-9]{64}"))) { "词库校验值有误" }
            item.copy(url = url(item.url, base), name = item.name.trim(), sha256 = item.sha256.lowercase())
        })
    }
}

internal fun CellDictionaryState.resolveSubscriptionIds(ids: Set<String>): Set<String> {
    val replacements = subscriptionReplacements()
    return ids.mapTo(linkedSetOf()) { replacements[it] ?: it }
}

internal fun CellDictionaryState.subscriptionReplacements(): Map<String, String> = subscriptions.flatMap { it.entries }
    .filter { it.pendingDictionaryId.isNotBlank() }.associate { it.dictionaryId to it.pendingDictionaryId }

internal fun CellDictionaryState.settleSubscriptions(replacements: Map<String, String>): CellDictionaryState = copy(
    selected = selected.mapTo(linkedSetOf()) { replacements[it] ?: it },
    subscriptions = subscriptions.map { source -> source.copy(entries = source.entries.map { entry ->
        replacements[entry.dictionaryId]?.let { applied ->
            entry.copy(dictionaryId = applied, pendingDictionaryId = entry.pendingDictionaryId.takeUnless { it == applied }.orEmpty())
        } ?: entry
    }) },
)

internal fun CellDictionaryState.subscriptionDictionaryIds(): Set<String> = subscriptions.flatMap { it.entries }
    .flatMap { listOf(it.dictionaryId, it.pendingDictionaryId) }.filter { it.isNotBlank() }.toSet()
