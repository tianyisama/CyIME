package com.kingzcheung.xime.settings

import java.io.File
import java.io.IOException
import java.security.MessageDigest
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.suspendCancellableCoroutine
import okhttp3.Call
import okhttp3.Callback
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import kotlin.coroutines.resumeWithException

internal data class DictionarySourceResponse(
    val notModified: Boolean,
    val etag: String,
    val lastModified: String,
    val sha256: String = "",
)

internal fun interface DictionarySourceFetcher {
    suspend fun fetch(url: String, etag: String, lastModified: String, target: File, maxBytes: Long,
        progress: (Long, Long) -> Unit): DictionarySourceResponse
}

internal class DictionarySourceDownloader(
    private val client: OkHttpClient = OkHttpClient.Builder().addInterceptor(CellDictionaryManager.permissionGuard)
        .connectTimeout(15, TimeUnit.SECONDS).readTimeout(30, TimeUnit.SECONDS)
        .callTimeout(3, TimeUnit.MINUTES).followSslRedirects(false).build(),
) : DictionarySourceFetcher {
    override suspend fun fetch(url: String, etag: String, lastModified: String, target: File, maxBytes: Long,
        progress: (Long, Long) -> Unit): DictionarySourceResponse = suspendCancellableCoroutine { continuation ->
        val request = Request.Builder().url(DictionarySourceCatalog.url(url)).apply {
            if (etag.isNotBlank()) header("If-None-Match", etag)
            if (lastModified.isNotBlank()) header("If-Modified-Since", lastModified)
        }.build()
        val call = client.newCall(request)
        continuation.invokeOnCancellation { call.cancel() }
        call.enqueue(object : Callback {
            override fun onFailure(call: Call, error: IOException) {
                target.delete()
                if (continuation.isActive) continuation.resumeWithException(error)
            }

            override fun onResponse(call: Call, response: Response) {
                try {
                    val result = response.use {
                        require(it.request.url.isHttps) { "更新链接必须使用 HTTPS" }
                        val tag = it.header("ETag") ?: if (it.code == 304) etag else ""
                        val modified = it.header("Last-Modified") ?: if (it.code == 304) lastModified else ""
                        if (it.code == 304) return@use DictionarySourceResponse(true, tag, modified)
                        require(it.isSuccessful) { "词库下载失败（HTTP ${it.code}）" }
                        val contentType = (it.header("Content-Type") ?: it.body?.contentType()?.toString()).orEmpty()
                        require(!contentType.contains("text/html", ignoreCase = true) &&
                            !contentType.contains("application/xhtml+xml", ignoreCase = true)) {
                            "链接返回了网页，请使用词库文件直链"
                        }
                        val body = requireNotNull(it.body) { "下载内容为空" }
                        val length = body.contentLength()
                        require(length <= maxBytes) { "下载文件超过大小限制" }
                        val hash = MessageDigest.getInstance("SHA-256")
                        var total = 0L
                        var reportedAt = 0L
                        target.parentFile?.mkdirs()
                        body.byteStream().use { input -> target.outputStream().use { output ->
                            val buffer = ByteArray(1 shl 16)
                            while (true) {
                                if (!continuation.isActive) throw IOException("下载已取消")
                                val count = input.read(buffer)
                                if (count < 0) break
                                total += count
                                require(total <= maxBytes) { "下载文件超过大小限制" }
                                output.write(buffer, 0, count)
                                hash.update(buffer, 0, count)
                                val now = System.nanoTime() / 1_000_000
                                if (now - reportedAt >= 200) { progress(total, length); reportedAt = now }
                            }
                        } }
                        require(total > 0 && (length < 0 || length == total)) { "词库下载不完整" }
                        progress(total, length)
                        DictionarySourceResponse(false, tag, modified,
                            hash.digest().joinToString("") { byte -> "%02x".format(byte) })
                    }
                    if (continuation.isActive) continuation.resumeWith(Result.success(result)) else target.delete()
                } catch (error: Exception) {
                    target.delete()
                    if (continuation.isActive) continuation.resumeWithException(error)
                }
            }
        })
    }
}
