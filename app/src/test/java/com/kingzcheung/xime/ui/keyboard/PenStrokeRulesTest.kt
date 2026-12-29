package com.kingzcheung.xime.ui.keyboard

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** 笔在键盘上：点键还是写字、防手掌（12-13 他：手指打字、笔写字）。 */
class PenStrokeRulesTest {
    @Test fun penTapWithJitterStaysATap() {
        val claim = PenStrokeClaim(claimPx = 30f, holdMs = 300, startX = 100f, startY = 100f, downTime = 0)
        assertFalse(claim.move(105f, 104f, 40))
        assertFalse(claim.claimed)
    }

    @Test fun penMovingFarEnoughIsWriting() {
        val claim = PenStrokeClaim(claimPx = 30f, holdMs = 300, startX = 100f, startY = 100f, downTime = 0)
        assertFalse(claim.move(115f, 100f, 30))
        assertTrue(claim.move(131f, 100f, 60))
        assertTrue(claim.claimed)
        assertFalse("只在确认那一下返回 true", claim.move(160f, 100f, 80))
    }

    @Test fun holdThenMoveIsLeftToLongPress() {
        val claim = PenStrokeClaim(claimPx = 30f, holdMs = 300, startX = 100f, startY = 100f, downTime = 0)
        assertFalse(claim.move(140f, 100f, 400))
        assertTrue(claim.abandoned)
        assertFalse(claim.move(200f, 100f, 420))
        assertFalse(claim.claimed)
    }

    @Test fun palmIsRejectedWhilePenIsDownAndShortlyAfter() {
        val palm = KeyboardPalmGuard(windowMs = 400)
        assertFalse(palm.rejectsTouch(1_000))
        palm.pen(pressed = true, now = 1_000)
        assertTrue(palm.rejectsTouch(5_000))
        palm.pen(pressed = false, now = 5_000)
        assertTrue(palm.rejectsTouch(5_300))
        assertFalse("写完马上用手指点空格要能点", palm.rejectsTouch(5_400))
    }

    @Test fun hoveringPenRejectsPalm() {
        val palm = KeyboardPalmGuard(windowMs = 400)
        palm.pen(pressed = false, now = 2_000)
        assertTrue(palm.rejectsTouch(2_100))
        assertFalse(palm.rejectsTouch(2_500))
    }

    @Test fun penClaimThresholdStaysConservativeOnKeyboardWithoutEatingTaps() {
        // 未打开手写面板时，键盘同时承载点按与笔写：门槛保守（24dp），点按微抖/轻滑（8~18dp）绝不误触发手写，
        // 明确划笔（>= 24dp）才接管写字。
        assertTrue(PEN_CLAIM_DP in 20f..30f)
        val density = 3f
        val claim = PenStrokeClaim(claimPx = PEN_CLAIM_DP * density, holdMs = 300, startX = 100f, startY = 100f, downTime = 0)
        assertFalse(claim.move(145f, 106f, 25)) // 15dp 轻滑仍是点按键
        assertTrue(claim.move(175f, 102f, 55))  // 25dp 明显笔画才接管手写
    }

    @Test fun penControlKeyBoundsDistinguishControlKeysAndExcludedToolbar() {
        val bounds = PenControlKeyBounds()
        bounds.update("delete", androidx.compose.ui.geometry.Rect(300f, 500f, 380f, 560f))
        bounds.updateExcluded("toolbar", androidx.compose.ui.geometry.Rect(0f, 0f, 400f, 120f))
        assertTrue(bounds.contains(androidx.compose.ui.geometry.Offset(340f, 530f)))
        assertFalse(bounds.contains(androidx.compose.ui.geometry.Offset(100f, 530f)))
        assertTrue(bounds.isExcluded(androidx.compose.ui.geometry.Offset(20f, 60f)))
        assertFalse(bounds.isExcluded(androidx.compose.ui.geometry.Offset(20f, 200f)))
        bounds.remove("delete")
        assertFalse(bounds.contains(androidx.compose.ui.geometry.Offset(340f, 530f)))
    }
}
