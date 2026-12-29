package com.kingzcheung.xime.model

import android.app.Application
import androidx.test.core.app.ApplicationProvider
import com.kingzcheung.xime.settings.SettingsPreferences
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class ContextPredictionSettingsTest {
    @Test fun defaultIsNativeAndExplicitChoiceSurvivesReadingAgain() {
        val context = ApplicationProvider.getApplicationContext<Application>()
        SettingsPreferences.getPrefsPublic(context).edit().clear().commit()
        assertEquals(ContextPrediction.NATIVE, ContextPrediction.selected(context))
        ContextPrediction.select(context, ContextModelCatalog.STANDARD)
        assertEquals(ContextModelCatalog.STANDARD, ContextPrediction.selected(context))
        ContextPrediction.select(context, ContextModelCatalog.LIGHT)
        assertEquals(ContextModelCatalog.LIGHT, ContextPrediction.selected(context))
        ContextPrediction.select(context, ContextPrediction.NATIVE)
        assertEquals(ContextPrediction.NATIVE, ContextPrediction.selected(context))
    }

    @Test fun smartUsesAnInstalledPairOrFallsBackToLightWithoutChangingTheChoice() {
        val context = ApplicationProvider.getApplicationContext<Application>()
        val smart = ContextPrediction.SMART
        ContextPrediction.select(context, smart)
        assertEquals(smart, ContextPrediction.selected(context))
        assertEquals(listOf(ContextModelCatalog.LIGHT), ContextPrediction.resources(smart, false))
        assertEquals(listOf(ContextModelCatalog.LIGHT, ContextModelCatalog.STANDARD),
            ContextPrediction.resources(smart, true))
        assertTrue(ContextPrediction.resources(ContextPrediction.NATIVE, true).isEmpty())
    }

    @Test fun unknownPreferenceFallsBackAndInvalidChoiceIsRejected() {
        val context = ApplicationProvider.getApplicationContext<Application>()
        SettingsPreferences.getPrefsPublic(context).edit().putString("context_prediction_model", "old-model").commit()
        assertEquals(ContextPrediction.NATIVE, ContextPrediction.selected(context))
        assertThrows(IllegalArgumentException::class.java) { ContextPrediction.select(context, "https://model.test") }
    }
}
