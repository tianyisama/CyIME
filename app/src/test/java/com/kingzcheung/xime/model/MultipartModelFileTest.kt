package com.kingzcheung.xime.model

import java.io.File
import java.io.IOException
import java.security.MessageDigest
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class MultipartModelFileTest {
    @get:Rule val temp = TemporaryFolder()
    private fun hash(bytes: ByteArray) = MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
    private val a = "first part".toByteArray()
    private val b = "second part".toByteArray()
    private fun info() = ModelFile("weights.onnx", "", hash(a + b), (a.size + b.size).toLong(), parts = listOf(
        ModelFilePart("https://model.test/0", hash(a), a.size.toLong()),
        ModelFilePart("https://model.test/1", hash(b), b.size.toLong())))

    @Test fun validPartsProduceOneVerifiedFileWithoutRetainedChunks() = runBlocking {
        val target = File(temp.root, "weights.onnx")
        val progress = mutableListOf<Float>()
        downloadMultipartModelFile(info(), target, download = { part, file, callback ->
            file.writeBytes(if (part.downloadUrl.endsWith('0')) a else b)
            callback(1f)
        }, progress = { progress += it })
        assertArrayEquals(a + b, target.readBytes())
        assertEquals(listOf(target.name), temp.root.listFiles()!!.map { it.name })
        assertEquals(1f, progress.last())
    }

    @Test fun restartReusesVerifiedChunksAndResumesTheInterruptedChunk() = runBlocking {
        val target = File(temp.root, "weights.onnx").apply { writeText("previous") }
        val requests = mutableListOf<Pair<String, Long>>()
        var interrupt = true
        suspend fun fetch() = downloadMultipartModelFile(info(), target, download = { part, file, _ ->
            val bytes = if (part.downloadUrl.endsWith('0')) a else b
            resumeInto(file, part.sizeBytes, open = { offset ->
                requests.add(part.downloadUrl.takeLast(1) to offset)
                val start = offset.toInt()
                val end = if (interrupt && bytes === b) 3 else bytes.size
                RangeResponse(if (start == 0) 200 else 206,
                    if (start == 0) null else "bytes $start-${bytes.lastIndex}/${bytes.size}",
                    (bytes.size - start).toLong(), bytes.copyOfRange(start, end).inputStream())
            })
        }, progress = {}, modelsRoot = temp.root)
        assertThrows(IOException::class.java) { runBlocking { fetch() } }
        assertEquals("previous", target.readText())
        interrupt = false
        fetch()
        assertEquals(listOf("0" to 0L, "1" to 0L, "1" to 3L), requests)
        assertArrayEquals(a + b, target.readBytes())
        assertTrue(File(temp.root, PartialDownloads.DIR).listFiles().orEmpty().isEmpty())
    }

    @Test fun failedPartDoesNotReplaceAnExistingFile() = runBlocking {
        val target = File(temp.root, "weights.onnx").apply { writeText("previous") }
        assertThrows(IOException::class.java) { runBlocking {
            downloadMultipartModelFile(info(), target, download = { part, file, _ ->
                if (part.downloadUrl.endsWith('1')) throw IOException("network failure")
                file.writeBytes(a)
            }, progress = {})
        } }
        assertEquals("previous", target.readText())
        assertEquals(1, temp.root.listFiles()!!.size)
    }

    @Test fun corruptPartAndIncorrectJoinedHashNeverPublish() = runBlocking {
        for (joined in listOf(false, true)) {
            val target = File(temp.root, "weights.onnx")
            assertThrows(IOException::class.java) { runBlocking {
                val file = if (joined) info().copy(sha256 = "0".repeat(64)) else info()
                downloadMultipartModelFile(file, target, download = { part, output, _ ->
                    output.writeBytes(if (!joined) ByteArray(part.sizeBytes.toInt()) else if (part.downloadUrl.endsWith('0')) a else b)
                }, progress = {})
            } }
            assertFalse(target.exists())
            assertTrue(temp.root.listFiles()!!.isEmpty())
        }
    }
}
