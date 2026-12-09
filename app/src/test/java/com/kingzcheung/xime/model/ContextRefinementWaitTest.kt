package com.kingzcheung.xime.model

import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
import org.junit.Test

class ContextRefinementWaitTest {
    @Test fun intermediateNativeOrderIsNotPublishedWhileScoring() = runTest {
        val tick = MutableStateFlow(0L)
        var state = 1
        val visible = mutableListOf("model-before")
        val result = async {
            awaitContextRefinement(250, { tick.value }, { v -> tick.first { it != v } }, { state }) { expired ->
                assertFalse(expired)
                "model-after".also(visible::add)
            }
        }
        runCurrent()
        assertEquals(listOf("model-before"), visible)
        state = 2
        tick.value++
        assertEquals("model-after", result.await())
        assertEquals(listOf("model-before", "model-after"), visible)
    }

    @Test fun failuresAndInapplicableMenusFinishWithoutWaiting() = runTest {
        val result = awaitContextRefinement(250, { 0 }, { error("No wait needed") }, { 0 }) { "native" }
        assertEquals("native", result)
    }

    @Test fun timeoutSuppressesLateScoringBeforePublishingFallback() = runTest {
        val tick = MutableStateFlow(0L)
        var suppress = false
        val result = awaitContextRefinement(250, { tick.value }, { v -> tick.first { it != v } }, { 1 }) { expired ->
            suppress = expired
            "fallback"
        }
        assertTrue(suppress)
        assertEquals("fallback", result)
    }

    @Test fun newInputAndCancellationNeverPublishTheOldMenu() = runTest {
        var published = false
        assertNull(awaitContextRefinement(250, { 0 }, { }, { -1 }) { published = true; "stale" })
        val job = async {
            awaitContextRefinement(250, { 0 }, { delay(500) }, { 1 }) { published = true; "stale" }
        }
        runCurrent()
        job.cancelAndJoin()
        assertFalse(published)
    }

    @Test fun completionBetweenStatusReadAndSubscriptionIsNotLost() = runTest {
        val tick = MutableStateFlow(0L)
        var calls = 0
        val result = awaitContextRefinement(250, { tick.value }, { v -> tick.first { it != v } }, {
            if (calls++ == 0) { tick.value++; 1 } else 2
        }) { "ranked" }
        assertEquals("ranked", result)
    }
}
