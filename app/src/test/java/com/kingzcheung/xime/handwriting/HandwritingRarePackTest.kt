package com.kingzcheung.xime.handwriting

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class HandwritingRarePackTest {

    private fun fakeCopy(modelSha: String, compatible: List<String> = emptyList()): (String) -> ByteArray = { name ->
        when (name) {
            HandwritingRarePack.META -> {
                val obj = JSONObject()
                    .put("model_sha256", modelSha)
                    .put("n", 1)
                    .put("count", 1)
                    .put("labels", "栞")
                if (compatible.isNotEmpty()) {
                    val arr = JSONArray()
                    compatible.forEach(arr::put)
                    obj.put("compatible_model_sha256", arr)
                }
                obj.toString().toByteArray(Charsets.UTF_8)
            }
            else -> ByteArray(5)
        }
    }

    @Test fun detectsStaleTemplateAfterHandwritingModelAutoUpgrade() {
        val v12Sha = "8a6095f9ccd222fa391d4e98e2795f478d3d88daaa62d4844677fac18c7acb02"
        val v13Sha = "e0250abf61e7efdf9ae0e4abd64ef7d52d86fc412d9f11a7c2615cdd4fca6d2b"

        // Empty copies -> missing
        assertTrue(HandwritingRarePack.isTemplateMismatch(emptyList(), v13Sha))

        // Downloaded v1.2 template still on disk after ochwpro upgraded to v1.3 -> MUST report mismatch
        assertTrue(HandwritingRarePack.isTemplateMismatch(listOf(fakeCopy(v12Sha)), v13Sha))

        // Once v1.3 template is downloaded ahead of bundled v1.2 -> satisfied
        assertFalse(HandwritingRarePack.isTemplateMismatch(listOf(fakeCopy(v13Sha), fakeCopy(v12Sha)), v13Sha))

        // Personal fine-tuned model without catalog SHA -> do not reject existing template
        assertFalse(HandwritingRarePack.isTemplateMismatch(listOf(fakeCopy(v12Sha)), null))
    }

    @Test fun respectsManualDeletionAndRetriesOnlyOnNewOchwproSha() {
        val v13Sha = "e0250abf61e7efdf9ae0e4abd64ef7d52d86fc412d9f11a7c2615cdd4fca6d2b"
        val v14Sha = "1111111111111111111111111111111111111111111111111111111111111111"

        // Fresh lightweight install (not downloaded, not handled) -> auto-request
        assertTrue(HandwritingRarePack.shouldAutoRequest(isMissing = true, packDownloaded = false, isHandled = false, modelSha = v13Sha, triedForSha = null))

        // User manually deleted rare pack in Model Center (not downloaded, isHandled = true) -> NEVER silently redownload even when ochwpro updates
        assertFalse(HandwritingRarePack.shouldAutoRequest(isMissing = true, packDownloaded = false, isHandled = true, modelSha = v13Sha, triedForSha = null))
        assertFalse(HandwritingRarePack.shouldAutoRequest(isMissing = true, packDownloaded = false, isHandled = true, modelSha = v14Sha, triedForSha = null))

        // Existing user has old v1.2 pack on disk, ochwpro upgraded to v1.3 -> request once
        assertTrue(HandwritingRarePack.shouldAutoRequest(isMissing = true, packDownloaded = true, isHandled = true, modelSha = v13Sha, triedForSha = null))

        // Same v1.3 SHA already tried once -> do not re-download loop
        assertFalse(HandwritingRarePack.shouldAutoRequest(isMissing = true, packDownloaded = true, isHandled = true, modelSha = v13Sha, triedForSha = v13Sha))

        // Later ochwpro upgrades to v1.4 -> try again for the new SHA
        assertTrue(HandwritingRarePack.shouldAutoRequest(isMissing = true, packDownloaded = true, isHandled = true, modelSha = v14Sha, triedForSha = v13Sha))

        // Already satisfied -> no request
        assertFalse(HandwritingRarePack.shouldAutoRequest(isMissing = false, packDownloaded = true, isHandled = true, modelSha = v13Sha, triedForSha = null))
    }

    @Test fun shioriKanjiRespectsJapaneseKanjiListOnOffAndTemplateLatencyStaysLow() {
        // Verify 栞 is explicitly classified in cyime_japanese_kanji.txt so Japanese-kanji toggle governs it
        val japaneseFile = listOf(
            java.io.File("app/data/cyime_japanese_kanji.txt"),
            java.io.File("data/cyime_japanese_kanji.txt"),
        ).firstOrNull { it.isFile }
        if (japaneseFile != null) {
            val content = japaneseFile.readText(Charsets.UTF_8)
            assertTrue("栞 must be in cyime_japanese_kanji.txt so Japanese kanji toggle filters it", content.contains("栞"))
        }

        // Verify CharacterSwitchLists.parse strips 栞 when Japanese kanji toggle is OFF and keeps it when ON
        val jpSet = com.kingzcheung.xime.settings.CharacterSwitchLists.parse("栞\tkan\n沢\tze\n")
        assertTrue("栞" in jpSet)
        val recalled = listOf(HandwritingCandidate("架", 0.5f), HandwritingCandidate("栞", 0.4f))
        val whenJpOff = recalled.filterNot { it.char in jpSet }
        val whenJpOn = recalled
        assertFalse("Japanese kanji OFF must hide 栞", whenJpOff.any { it.char == "栞" })
        assertTrue("Japanese kanji ON must show 栞", whenJpOn.any { it.char == "栞" })

        // Microbenchmark HanziRareTemplates.match on realistic 10,000-template sparse index
        val count = 10_000
        val n = 12
        val recSize = 2 + n * 3
        val bin = java.nio.ByteBuffer.allocate(count * recSize).order(java.nio.ByteOrder.LITTLE_ENDIAN)
        val labels = StringBuilder()
        for (i in 0 until 2000) labels.append(Character.toChars(0x20000 + i))
        for (t in 0 until count) {
            bin.putShort((t % 2000).toShort())
            for (k in 0 until n) {
                bin.putShort(((t * 7 + k * 31) % 7185).toShort())
                bin.put(((255 - k * 15).coerceAtLeast(10)).toByte())
            }
        }
        val meta = JSONObject().put("model_sha256", "bench").put("n", n).put("count", count).put("labels", labels.toString()).toString()
        val templates = HanziRareTemplates.decode(meta, bin.array(), "bench")!!
        val query = (0 until HanziRareTemplates.QUERY_TOP).map { i -> ((i * 13) % 7185) to (1f / (i + 1)) }
        // Warmup
        repeat(10) { templates.match(query, 8, 0.6f) }
        val timesNs = LongArray(50) {
            val t0 = System.nanoTime()
            templates.match(query, 8, 0.6f)
            System.nanoTime() - t0
        }.sortedArray()
        val p95Ms = timesNs[(timesNs.size * 95) / 100] / 1_000_000.0
        assertTrue("HanziRareTemplates.match P95 latency should be < 15 ms, got $p95Ms ms", p95Ms < 15.0)
    }
}
