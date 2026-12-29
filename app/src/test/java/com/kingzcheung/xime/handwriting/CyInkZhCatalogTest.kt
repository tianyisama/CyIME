package com.kingzcheung.xime.handwriting

import com.kingzcheung.xime.model.BuiltinModelCatalog
import com.kingzcheung.xime.model.BundledModelInstaller
import com.kingzcheung.xime.model.DefaultModelInstaller
import com.kingzcheung.xime.model.ModelCategory
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.ByteBuffer
import java.nio.ByteOrder

class CyInkZhCatalogTest {
    @Test fun `CyInk-Zh v3_1 is registered as an optional handwriting model without replacing ochwpro default`() {
        val model = BuiltinModelCatalog.models.firstOrNull { it.id == CyInkZhRecognizer.MODEL_ID }
        assertNotNull("BuiltinModelCatalog should include CyInk-Zh optional model", model)
        model!!
        assertEquals(ModelCategory.HANDWRITING, model.category)
        val version = model.resolvedVersion()
        assertNotNull(version)
        version!!
        assertEquals("v3.1", version.version)
        assertEquals(
            setOf(CyInkZhRecognizer.FILE_2D, CyInkZhRecognizer.FILE_BOUNDARY, CyInkZhRecognizer.FILE_META),
            version.files.map { it.name }.toSet(),
        )
        assertTrue(version.files.all { it.sha256.length == 64 && it.sizeBytes > 0L && it.mirrors.isNotEmpty() })

        // Default handwriting model must remain ochwpro.
        assertTrue("ochwpro" in DefaultModelInstaller.modelIds)
        assertTrue("ochwpro" in BundledModelInstaller.modelIds)
        assertFalse(CyInkZhRecognizer.MODEL_ID in DefaultModelInstaller.modelIds)
        assertFalse(CyInkZhRecognizer.MODEL_ID in BundledModelInstaller.modelIds)
    }

    @Test fun `parseMeta accepts valid CYZN v2 binary header and vocab table`() {
        val vocab = listOf("?", "一", "二")
        val vocabBytes = vocab.joinToString("\n").toByteArray(Charsets.UTF_8)
        val numClasses = vocab.size
        val rwLen = 8
        val w2Count = 1
        val total = 4 + 2 + 2 + 12 + 28 + 4 + rwLen * 4 + numClasses * 4 + 4 + vocabBytes.size + 4 + w2Count * 5
        val buf = ByteBuffer.allocate(total).order(ByteOrder.LITTLE_ENDIAN)
        buf.putInt(CyInkZhRecognizer.MAGIC)
        buf.putShort(CyInkZhRecognizer.META_VERSION.toShort())
        buf.putShort(0)
        buf.putInt(numClasses)
        buf.putInt(2)
        buf.putInt(3)
        repeat(7) { buf.putFloat(0.5f) }
        buf.putInt(rwLen)
        repeat(rwLen) { buf.putFloat(1.0f) }
        repeat(numClasses) { buf.putFloat(-1.0f) }
        buf.putInt(vocabBytes.size)
        buf.put(vocabBytes)
        buf.putInt(w2Count)
        buf.putInt((1 shl 16) or 2)
        buf.put(200.toByte())

        val parsed = CyInkZhRecognizer.parseMeta(buf.array())
        assertNotNull(parsed)
        parsed!!
        assertEquals(3, parsed.numClasses)
        assertEquals(listOf("?", "一", "二"), parsed.vocab.toList())
        assertTrue(CyInkZhRecognizer.lookupWord2Bonus(parsed, 1, 2) > 0.55f)
    }
}
