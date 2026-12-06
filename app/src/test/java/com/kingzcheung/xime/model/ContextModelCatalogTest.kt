package com.kingzcheung.xime.model

import org.junit.Assert.*
import org.junit.Test

class ContextModelCatalogTest {
    @Test fun bothContextModelsArePinnedAndDoNotOverwriteRimeAssets() {
        ContextModelCatalog.models.forEach { model ->
            assertFalse(usesRimeModelAssets(model))
            assertTrue(RemoteModelVersions.pinned(model.resolvedVersion()!!))
            assertTrue(model.files.none { it.name == "t9_ngram.lm" })
        }
        assertTrue(usesRimeModelAssets(CandidateModelCatalog.models.first()))
    }

    @Test fun standardModelAutomaticallyResolvesItsSharedLightDependency() {
        val models = ContextModelCatalog.models.associateBy { it.id }
        assertEquals(listOf(ContextModelCatalog.LIGHT),
            modelDependencyOrder(models.getValue(ContextModelCatalog.STANDARD), models::get).map { it.id })
    }

    @Test fun invalidDependencyGraphsAreRejectedBeforeAnyDownload() {
        val a = ModelInfo("a", "a", "", ModelCategory.OTHER, dependencies = listOf("b"))
        val b = ModelInfo("b", "b", "", ModelCategory.OTHER, dependencies = listOf("a"))
        assertThrows(IllegalArgumentException::class.java) { modelDependencyOrder(a, mapOf("a" to a, "b" to b)::get) }
        assertThrows(IllegalArgumentException::class.java) { modelDependencyOrder(a) { null } }
    }
}
