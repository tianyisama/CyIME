package com.kingzcheung.xime.settings

import java.io.File
import java.nio.file.Files
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import okhttp3.HttpUrl.Companion.toHttpUrl

internal data class DictionarySubscriptionProgress(val name: String, val downloaded: Long = 0, val total: Long = -1,
    val parsing: Boolean = false)
internal data class DictionarySubscriptionResult(val changed: Boolean, val available: Int)

internal class DictionarySubscriptionManager(
    private val store: CellDictionaryStore,
    private val fetcher: DictionarySourceFetcher,
    private val annotator: () -> TxtCellDictionary.Annotator? = { null },
    private val now: () -> Long = System::currentTimeMillis,
) {
    private val sources = DictionarySubscriptionStore(store)
    private val annotations by lazy(annotator)

    suspend fun sync(id: String, requestedKey: String? = null, selectNew: Boolean = false,
        progress: (DictionarySubscriptionProgress) -> Unit = {}): DictionarySubscriptionResult {
        store.directory.mkdirs()
        val source = sources.begin(id, now())
        val staging = Files.createTempDirectory(store.directory.toPath(), ".subscription-").toFile()
        try {
            val installed = store.read().installed.associateBy { it.id }
            val old = source.entries.associateBy { it.key }
            val versions = mutableListOf<StagedSubscribedDictionary>()
            var downloaded = 0L
            val title: String
            val entries: List<SubscribedDictionary>
            val rootResponse: DictionarySourceResponse
            if (source.kind == DictionarySubscription.FILE) {
                title = source.name.ifBlank { defaultName(source.url) }
                val previous = old["file"]
                val body = File(staging, "download")
                val cached = cachePresent(previous, installed) && previous?.url == source.url
                rootResponse = fetcher.fetch(source.url, if (cached) previous?.etag.orEmpty() else "",
                    if (cached) previous?.lastModified.orEmpty() else "", body, TxtCellDictionary.MAX_BYTES.toLong()) { bytes, total ->
                    progress(DictionarySubscriptionProgress(title, bytes, total))
                }
                val incoming = SubscribedDictionary("file", title, source.url,
                    etag = rootResponse.etag, lastModified = rootResponse.lastModified, conversionVersion = CONVERSION_VERSION)
                if (rootResponse.notModified) require(cached && cachePresent(previous, installed)) { "服务器返回了无法使用的缓存" }
                else if (!cached || installed[previous?.latestId]?.sha256 != rootResponse.sha256) {
                    progress(DictionarySubscriptionProgress(title, parsing = true))
                    versions += convert(source, incoming, body, File(staging, "converted"))
                }
                entries = listOf(incoming)
            } else {
                require(source.kind == DictionarySubscription.MANIFEST) { "未知来源类型" }
                val catalogFile = File(staging, "catalog")
                rootResponse = fetcher.fetch(source.url, source.etag, source.lastModified,
                    catalogFile, DictionarySourceCatalog.MAX_BYTES.toLong()) { bytes, total ->
                    progress(DictionarySubscriptionProgress(source.name.ifBlank { "词库清单" }, bytes, total))
                }
                val manifest = if (rootResponse.notModified) {
                    require(source.lastSuccessAt > 0) { "服务器返回了无法使用的清单缓存" }
                    DictionarySourceManifest(DictionarySourceCatalog.FORMAT, source.name,
                        source.entries.filter { it.available }.map { DictionarySourceFile(it.key, it.name, it.url, it.sha256, it.version) })
                } else DictionarySourceCatalog.parse(catalogFile.readBytes(), source.url)
                title = manifest.name.ifBlank { defaultName(source.url) }
                require(requestedKey == null || manifest.dictionaries.any { it.id == requestedKey }) { "清单已移除此词库" }
                entries = manifest.dictionaries.mapIndexed { index, descriptor ->
                    currentCoroutineContext().ensureActive()
                    val previous = old[descriptor.id]
                    var incoming = SubscribedDictionary(descriptor.id, descriptor.name, descriptor.url,
                        descriptor.sha256, descriptor.version, conversionVersion = CONVERSION_VERSION)
                    val cached = cachePresent(previous, installed)
                    val sameUrl = previous?.url == incoming.url
                    if (sameUrl) incoming = incoming.copy(etag = previous?.etag.orEmpty(), lastModified = previous?.lastModified.orEmpty())
                    val obtained = previous?.latestId?.isNotBlank() == true
                    if (!obtained && requestedKey != descriptor.id) return@mapIndexed incoming
                    // A pinned copy already installed does not need a second download from a changed mirror.
                    if (cached && incoming.sha256.isNotEmpty() && installed[previous?.latestId]?.sha256 == incoming.sha256)
                        return@mapIndexed incoming
                    val validatorValid = cached && sameUrl && (incoming.sha256.isEmpty() || incoming.sha256 == previous?.sha256)
                    val body = File(staging, "download-$index")
                    val response = fetcher.fetch(incoming.url,
                        if (validatorValid) incoming.etag else "", if (validatorValid) incoming.lastModified else "",
                        body, TxtCellDictionary.MAX_BYTES.toLong()) { bytes, total ->
                        progress(DictionarySubscriptionProgress(incoming.name, bytes, total))
                    }
                    incoming = incoming.copy(etag = response.etag, lastModified = response.lastModified)
                    if (response.notModified) {
                        require(validatorValid && cachePresent(previous, installed)) { "服务器返回了无法使用的缓存" }
                    } else {
                        require(incoming.sha256.isEmpty() || incoming.sha256 == response.sha256) { "「${incoming.name}」校验失败，已保留旧版" }
                        downloaded += body.length()
                        require(downloaded <= MAX_BATCH_BYTES) { "单个来源本次更新超过 512 MB" }
                        if (!cached || installed[previous?.latestId]?.sha256 != response.sha256) {
                            progress(DictionarySubscriptionProgress(incoming.name, parsing = true))
                            versions += convert(source, incoming, body, File(staging, "converted-$index"))
                        }
                    }
                    incoming
                }
            }
            currentCoroutineContext().ensureActive()
            val changed = sources.publish(source, title, entries, versions, rootResponse.etag,
                rootResponse.lastModified, now(), selectNew)
            return DictionarySubscriptionResult(changed, entries.size)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (changed: SubscriptionChanged) {
            throw changed
        } catch (error: Exception) {
            val message = when (error) {
                is IllegalArgumentException -> error.message ?: "词库格式有误"
                else -> "更新失败，已保留原有词库"
            }
            sources.failed(source, message)
            throw IllegalStateException(message, error)
        } finally {
            staging.deleteRecursively()
        }
    }

    private fun cachePresent(entry: SubscribedDictionary?, installed: Map<String, InstalledCellDictionary>): Boolean {
        if (entry == null || entry.conversionVersion != CONVERSION_VERSION) return false
        val item = installed[entry.latestId] ?: return false
        return store.dictionaryFile(item.id).isFile &&
            (item.english == 0 || File(store.directory, "cell_${item.id}.en.txt").isFile) &&
            (item.stroke == 0 || store.strokeWordsFile(item.id).isFile) &&
            (item.mixed == 0 || store.mixedWordsFile(item.id).isFile)
    }

    private fun convert(source: DictionarySubscription, descriptor: SubscribedDictionary, raw: File,
        directory: File): StagedSubscribedDictionary {
        val converted = CellDictionaryStore(directory)
        val imported = raw.inputStream().use { converted.installFile(it, annotations) }
        require(imported.count + imported.english + imported.stroke + imported.mixed > 0) { "「${descriptor.name}」没有有效词条，请使用词库文件或清单链接" }
        val dictionary = converted.dictionaryFile(imported.id)
        val english = File(directory, "cell_${imported.id}.en.txt").takeIf { it.isFile }
        val stroke = converted.strokeWordsFile(imported.id).takeIf { it.isFile }
        val mixed = converted.mixedWordsFile(imported.id).takeIf { it.isFile }
        val fingerprint = listOf(source.id, descriptor.key, imported.sha256, CONVERSION_VERSION.toString(),
            DictionarySubscriptionStore.fileHash(dictionary), english?.let(DictionarySubscriptionStore::fileHash).orEmpty(),
            stroke?.let(DictionarySubscriptionStore::fileHash).orEmpty(),
            mixed?.let(DictionarySubscriptionStore::fileHash).orEmpty()).joinToString("\n")
        val id = "local_" + CellDictionaryStore.digest(fingerprint.toByteArray()).take(24)
        val renamed = File(directory, "published.dict.yaml")
        dictionary.bufferedReader().use { input -> renamed.bufferedWriter().use { output ->
            var header = true
            input.forEachLine { line ->
                output.appendLine(if (header && line == "name: cell_${imported.id}") "name: cell_$id" else line)
                if (line == "...") header = false
            }
        } }
        return StagedSubscribedDictionary(descriptor.key,
            imported.copy(id = id, name = descriptor.name, category = "订阅词库", sourceUrl = descriptor.url), renamed, english, stroke, mixed)
    }

    companion object {
        private const val CONVERSION_VERSION = 2
        private const val MAX_BATCH_BYTES = 512L * 1024 * 1024
        private fun defaultName(url: String): String = url.toHttpUrl().let {
            it.pathSegments.lastOrNull { part -> part.isNotBlank() }?.removeSuffix(".dict.yaml") ?: it.host
        }.take(128)
    }
}
