package com.kingzcheung.xime.model

import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.UUID
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

/** Parts exist only in the staging directory; a complete verified file is published once. */
internal suspend fun downloadMultipartModelFile(file: ModelFile, target: File,
    download: suspend (ModelFilePart, File, (Float) -> Unit) -> Unit, progress: (Float) -> Unit) {
    require(file.parts.isNotEmpty() && file.parts.size <= 256 && file.sizeBytes > 0 &&
        file.parts.all { it.sizeBytes > 0 && it.sha256.matches(Regex("[a-fA-F0-9]{64}")) } &&
        file.parts.sumOf { it.sizeBytes } == file.sizeBytes && file.sha256.matches(Regex("[a-fA-F0-9]{64}"))) {
        "模型分片清单有误"
    }
    target.parentFile.mkdirs()
    val token = UUID.randomUUID().toString()
    val assembled = File(target.parentFile, ".$token.assembling")
    val partFile = File(target.parentFile, ".$token.chunk")
    try {
        var completed = 0L
        assembled.outputStream().use { output ->
            file.parts.forEach { part ->
                currentCoroutineContext().ensureActive()
                download(part, partFile) { fraction -> progress(((completed + part.sizeBytes * fraction) / file.sizeBytes).toFloat()) }
                if (!partFile.isFile || partFile.length() != part.sizeBytes) throw IOException("模型分片不完整")
                verifyModelDigest(partFile, part.sha256)
                partFile.inputStream().use { input ->
                    val buffer = ByteArray(1 shl 16)
                    while (true) {
                        currentCoroutineContext().ensureActive()
                        val count = input.read(buffer)
                        if (count < 0) break
                        output.write(buffer, 0, count)
                    }
                }
                completed += part.sizeBytes
                partFile.delete()
            }
        }
        verifyModelDigest(assembled, file.sha256)
        currentCoroutineContext().ensureActive()
        Files.move(assembled.toPath(), target.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
        progress(1f)
    } finally { assembled.delete(); partFile.delete() }
}
