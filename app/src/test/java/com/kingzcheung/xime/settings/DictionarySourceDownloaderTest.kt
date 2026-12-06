package com.kingzcheung.xime.settings

import java.util.concurrent.TimeUnit
import kotlinx.coroutines.runBlocking
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import okio.BufferedSource
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class DictionarySourceDownloaderTest {
    @get:Rule val temp = TemporaryFolder()

    private fun client(body: ResponseBody, code: Int = 200, block: (okhttp3.Request) -> Unit = {}) =
        OkHttpClient.Builder().callTimeout(5, TimeUnit.SECONDS).addInterceptor { chain ->
            block(chain.request())
            Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1).code(code).message("test").body(body).build()
        }.build()

    @Test fun conditionalHeadersAreSentAnd304DoesNotCreateAnEmptyReplacement() = runBlocking {
        val client = client("".toResponseBody(), 304) { request ->
            assertEquals("tag", request.header("If-None-Match"))
            assertEquals("yesterday", request.header("If-Modified-Since"))
        }
        try {
            val target = java.io.File(temp.root, "body")
            val result = DictionarySourceDownloader(client).fetch("https://source.test/file", "tag", "yesterday", target, 100) { _, _ -> }
            assertTrue(result.notModified)
            assertEquals("tag", result.etag)
            assertFalse(target.exists())
        } finally { client.dispatcher.executorService.shutdown() }
    }

    @Test fun incompleteAndOversizeBodiesNeverLeaveAnInstallableFile() {
        for ((length, limit) in listOf(10L to 100L, 20L to 8L, -1L to 2L)) {
            val body = object : ResponseBody() {
                override fun contentType() = "text/plain".toMediaType()
                override fun contentLength() = length
                override fun source(): BufferedSource = Buffer().writeUtf8("abc")
            }
            val client = client(body)
            try {
                val target = java.io.File(temp.root, "body-$length")
                assertThrows(Exception::class.java) { runBlocking {
                    DictionarySourceDownloader(client).fetch("https://source.test/file", "", "", target, limit) { _, _ -> }
                } }
                assertFalse(target.exists())
            } finally { client.dispatcher.executorService.shutdown() }
        }
    }

    @Test fun htmlAndHttpErrorsAreRejectedBeforeImport() {
        for ((body, code) in listOf("<html>Not a dictionary</html>".toResponseBody("text/html".toMediaType()) to 200,
            "not found".toResponseBody() to 404)) {
            val client = client(body, code)
            try {
                val target = java.io.File(temp.root, "html")
                assertThrows(Exception::class.java) { runBlocking {
                    DictionarySourceDownloader(client).fetch("https://source.test/file", "", "", target, 100) { _, _ -> }
                } }
                assertFalse(target.exists())
            } finally { client.dispatcher.executorService.shutdown() }
        }
    }

    @Test fun aNewBodyWithoutValidatorsClearsThePreviousEtag() = runBlocking {
        val client = client("abc".toResponseBody())
        try {
            val target = java.io.File(temp.root, "body")
            val result = DictionarySourceDownloader(client).fetch("https://source.test/file", "old", "old-date", target, 100) { _, _ -> }
            assertFalse(result.notModified)
            assertEquals("", result.etag)
            assertEquals("", result.lastModified)
            assertEquals(CellDictionaryStore.digest("abc".toByteArray()), result.sha256)
        } finally { client.dispatcher.executorService.shutdown() }
    }
}
