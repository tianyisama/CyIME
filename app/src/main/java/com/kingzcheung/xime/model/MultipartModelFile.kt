package com.kingzcheung.xime.model

import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.UUID
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

/** Keep resumable parts until the assembled file is verified. Only the finished file is published. */
internal suspend fun downloadMultipartModelFile(file: ModelFile, target: File,
    download: suspend (ModelFilePart, File, (Float) -> Unit) -> Unit, progress: (Float) -> Unit,
    modelsRoot: File? = null) {
    require(file.parts.isNotEmpty() && file.parts.size <= 256 && file.sizeBytes > 0 &&
        file.parts.all { it.sizeBytes > 0 && it.sha256.matches(Regex("[a-fA-F0-9]{64}")) } &&
        file.parts.sumOf { it.sizeBytes } == file.sizeBytes && file.sha256.matches(Regex("[a-fA-F0-9]{64}"))) {
        "模型分片清单有误"
    }
    target.parentFile.mkdirs()
    val token = UUID.randomUUID().toString()
    val assembled = File(target.parentFile, ".$token.assembling")
    val temporary = File(target.parentFile, ".$token.chunk")
    val cached = mutableSetOf<File>()
    try {
        var completed = 0L
        assembled.outputStream().use { output ->
            file.parts.forEach { part ->
                currentCoroutineContext().ensureActive()
                // A cancelled later part must not discard already verified chunks.
                val partFile = if (modelsRoot == null) temporary else
                    PartialDownloads.partialFile(modelsRoot, part.sha256, part.downloadUrl).also { cached.add(it) }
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
                if (partFile == temporary) temporary.delete()
            }
        }
        verifyModelDigest(assembled, file.sha256)
        currentCoroutineContext().ensureActive()
        Files.move(assembled.toPath(), target.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
        cached.forEach { it.delete() }
        progress(1f)
    } finally { assembled.delete(); temporary.delete() }
}
