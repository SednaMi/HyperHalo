package com.hyperhalo.xposed

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class BarometerPressTrackerTest {

    private val screenW = 1120
    private val screenH = 2436
    private val excludeBottom = 114f
    private val slop = 66f

    private fun down(tracker: BarometerPressTracker, nowMs: Long, x: Float = 560f, y: Float = 1200f): BarometerPressTracker.Action.StartSampling {
        val action = tracker.onTouch(
            actionMasked = BarometerPressTracker.ACTION_DOWN,
            pointerCount = 1,
            x = x,
            y = y,
            screenW = screenW,
            screenH = screenH,
            bottomExcludePx = excludeBottom,
            slopPx = slop,
            nowMs = nowMs
        )
        assertTrue("Expected StartSampling but got $action", action is BarometerPressTracker.Action.StartSampling)
        return action as BarometerPressTracker.Action.StartSampling
    }

    @Test
    fun firesOnSteadyHoldWithRealisticBmp5SpikeAndEmitsImmediatePressProgress() {
        val tracker = BarometerPressTracker()
        val start = down(tracker, nowMs = 1000L)
        assertTrue(tracker.isTracking())
        assertFalse(tracker.isFeedbackActive())

        // Baseline sample (810.73 hPa from device BMP5)
        assertEquals(
            BarometerPressTracker.Action.None,
            tracker.onPressureSample(start.generation, 810.73f, 0.45f, 1000L)
        )
        // First rising sample above threshold (+0.54 hPa) -> immediately emits full-progress PressProgress!
        val firstRise = tracker.onPressureSample(start.generation, 811.27f, 0.45f, 1040L)
        assertTrue("Expected PressProgress on first spike, got $firstRise", firstRise is BarometerPressTracker.Action.PressProgress)
        val p1 = firstRise as BarometerPressTracker.Action.PressProgress
        assertTrue(p1.isInitial)
        assertEquals(1.0f, p1.progress, 0.01f)
        assertEquals(560f, p1.anchorX, 0.01f)
        assertEquals(1200f, p1.anchorY, 0.01f)
        assertTrue(tracker.isFeedbackActive())

        // Second consecutive sample above threshold (+0.62 hPa) -> fires with anchor coords!
        val fire = tracker.onPressureSample(start.generation, 811.35f, 0.45f, 1080L)
        assertTrue(fire is BarometerPressTracker.Action.FireTrigger)
        val trigger = fire as BarometerPressTracker.Action.FireTrigger
        assertEquals(560f, trigger.anchorX, 0.01f)
        assertEquals(1200f, trigger.anchorY, 0.01f)
        assertFalse(tracker.isTracking())
        assertFalse(tracker.isFeedbackActive())
    }

    @Test
    fun firesFastOnSharpSpikeAfterRisingSample() {
        val tracker = BarometerPressTracker()
        val start = down(tracker, nowMs = 1000L)

        assertEquals(
            BarometerPressTracker.Action.None,
            tracker.onPressureSample(start.generation, 810.70f, 0.45f, 1000L)
        )
        // Rising sample (+0.25 hPa >= engageDelta 0.126 hPa) -> immediate PressProgress!
        val rise = tracker.onPressureSample(start.generation, 810.95f, 0.45f, 1030L)
        assertTrue("Expected PressProgress on rising sample, got $rise", rise is BarometerPressTracker.Action.PressProgress)
        val progress = rise as BarometerPressTracker.Action.PressProgress
        assertTrue(progress.isInitial)
        assertTrue("Expected mid progress in (0.1, 0.9), got ${progress.progress}", progress.progress in 0.1f..0.9f)

        // Sharp spike >= 1.25 * 0.45 -> fires immediately
        val fire = tracker.onPressureSample(start.generation, 811.45f, 0.45f, 1060L)
        assertTrue(fire is BarometerPressTracker.Action.FireTrigger)
        assertFalse(tracker.isTracking())
    }

    @Test
    fun emitsSmoothAnalogProgressWithHysteresisAndCancelOnBackoff() {
        val tracker = BarometerPressTracker()
        val start = down(tracker, nowMs = 1000L, x = 420f, y = 980f)

        // Baseline
        assertEquals(BarometerPressTracker.Action.None, tracker.onPressureSample(start.generation, 810.00f, 0.45f, 1000L))
        // Tiny ambient noise (+0.05 hPa < engageDelta 0.126) -> ignored
        assertEquals(BarometerPressTracker.Action.None, tracker.onPressureSample(start.generation, 810.05f, 0.45f, 1010L))
        assertFalse(tracker.isFeedbackActive())

        // Crosses engage threshold (+0.15 hPa) -> initial PressProgress immediately (0ms delay)
        val engage = tracker.onPressureSample(start.generation, 810.15f, 0.45f, 1020L)
        assertTrue(engage is BarometerPressTracker.Action.PressProgress)
        val pEngage = engage as BarometerPressTracker.Action.PressProgress
        assertTrue(pEngage.isInitial)
        assertTrue(pEngage.progress in 0.08f..0.35f)
        assertEquals(420f, pEngage.anchorX, 0.01f)
        assertEquals(980f, pEngage.anchorY, 0.01f)
        assertTrue(tracker.isFeedbackActive())

        // Rapid sample within 16ms throttle window (not reaching 1.0) -> throttled to None
        assertEquals(BarometerPressTracker.Action.None, tracker.onPressureSample(start.generation, 810.22f, 0.45f, 1028L))

        // After 16ms with meaningful step (+0.30 hPa) -> emits non-initial PressProgress higher than pEngage
        val mid = tracker.onPressureSample(start.generation, 810.30f, 0.45f, 1040L)
        assertTrue(mid is BarometerPressTracker.Action.PressProgress)
        val pMid = mid as BarometerPressTracker.Action.PressProgress
        assertFalse(pMid.isInitial)
        assertTrue(pMid.progress > pEngage.progress)

        // Small dip (+0.10 hPa, still >= disengageDelta 0.063) -> hysteresis keeps feedback active (no PressCancel!)
        val dip = tracker.onPressureSample(start.generation, 810.10f, 0.45f, 1060L)
        assertFalse("Hysteresis should not cancel above disengageDelta", dip is BarometerPressTracker.Action.PressCancel)
        assertTrue(tracker.isFeedbackActive())

        // User backs off pressure below disengageDelta (+0.04 hPa < 0.063) -> emits PressCancel, keeps tracking!
        val cancel = tracker.onPressureSample(start.generation, 810.04f, 0.45f, 1080L)
        assertEquals(BarometerPressTracker.Action.PressCancel(start.generation), cancel)
        assertTrue(tracker.isTracking())
        assertFalse(tracker.isFeedbackActive())

        // Pressing again before lifting re-engages cleanly with isInitial = true
        val reEngage = tracker.onPressureSample(start.generation, 810.25f, 0.45f, 1110L)
        assertTrue(reEngage is BarometerPressTracker.Action.PressProgress)
        assertTrue((reEngage as BarometerPressTracker.Action.PressProgress).isInitial)
        assertTrue(tracker.isFeedbackActive())

        // Lifting finger stops sampling & clears feedback state
        assertEquals(
            BarometerPressTracker.Action.StopSampling,
            tracker.onTouch(BarometerPressTracker.ACTION_UP, 1, 420f, 980f, screenW, screenH, excludeBottom, slop, 1130L)
        )
        assertFalse(tracker.isTracking())
        assertFalse(tracker.isFeedbackActive())
    }

    @Test
    fun ignoresTapScrollMultiTouchBottomZoneAndGlitchSpikes() {
        val tracker = BarometerPressTracker()

        // Bottom gesture bar excluded
        val bottom = tracker.onTouch(
            BarometerPressTracker.ACTION_DOWN, 1, 560f, screenH - 40f, screenW, screenH, excludeBottom, slop, 1000L
        )
        assertEquals(BarometerPressTracker.Action.None, bottom)
        assertFalse(tracker.isTracking())

        // Normal tap releases early
        down(tracker, nowMs = 1000L)
        assertEquals(
            BarometerPressTracker.Action.StopSampling,
            tracker.onTouch(BarometerPressTracker.ACTION_UP, 1, 560f, 1200f, screenW, screenH, excludeBottom, slop, 1050L)
        )
        assertFalse(tracker.isTracking())

        // Scroll past slop stops sampling
        down(tracker, nowMs = 1200L)
        assertEquals(
            BarometerPressTracker.Action.StopSampling,
            tracker.onTouch(BarometerPressTracker.ACTION_MOVE, 1, 560f, 1200f + slop + 5f, screenW, screenH, excludeBottom, slop, 1260L)
        )

        // Multi-touch stops sampling
        down(tracker, nowMs = 1400L)
        assertEquals(
            BarometerPressTracker.Action.StopSampling,
            tracker.onTouch(BarometerPressTracker.ACTION_POINTER_DOWN, 2, 560f, 1200f, screenW, screenH, excludeBottom, slop, 1450L)
        )

        // Glitch spike > 15 hPa ignored (never triggers FireTrigger or PressProgress)
        val gStart = down(tracker, nowMs = 1600L)
        assertEquals(BarometerPressTracker.Action.None, tracker.onPressureSample(gStart.generation, 810.0f, 0.45f, 1600L))
        assertEquals(BarometerPressTracker.Action.None, tracker.onPressureSample(gStart.generation, 840.0f, 0.45f, 1650L))
        assertEquals(BarometerPressTracker.Action.None, tracker.onPressureSample(gStart.generation, 845.0f, 0.45f, 1700L))
        assertTrue(tracker.isTracking())
        assertFalse(tracker.isFeedbackActive())
    }

    @Test
    fun respectsCooldownAndMaxHoldTimeout() {
        val tracker = BarometerPressTracker()
        val first = down(tracker, nowMs = 1000L)
        tracker.onPressureSample(first.generation, 810.70f, 0.45f, 1000L)
        tracker.onPressureSample(first.generation, 811.25f, 0.45f, 1040L)
        val fired = tracker.onPressureSample(first.generation, 811.35f, 0.45f, 1080L)
        assertTrue(fired is BarometerPressTracker.Action.FireTrigger)

        // Inside 1100ms cooldown -> does not arm
        assertEquals(
            BarometerPressTracker.Action.None,
            tracker.onTouch(BarometerPressTracker.ACTION_DOWN, 1, 560f, 1200f, screenW, screenH, excludeBottom, slop, 1500L)
        )

        // After cooldown -> arms and times out cleanly
        val second = down(tracker, nowMs = 2300L)
        assertEquals(BarometerPressTracker.Action.StopSampling, tracker.onTimeout(second.generation))
        assertFalse(tracker.isTracking())

        // Elapsed > maxHoldMs stops sampling on sample arrival
        val third = down(tracker, nowMs = 3000L)
        assertEquals(
            BarometerPressTracker.Action.StopSampling,
            tracker.onPressureSample(third.generation, 810.70f, 0.45f, 3000L + tracker.maxHoldMs + 10L)
        )
        assertFalse(tracker.isTracking())
    }

    @Test
    fun supportsShorterCooldownOverrideForSequentialBarometerMultiCollect() {
        val tracker = BarometerPressTracker()
        val first = down(tracker, nowMs = 1000L)
        tracker.onPressureSample(first.generation, 810.70f, 0.45f, 1000L)
        tracker.onPressureSample(first.generation, 811.25f, 0.45f, 1040L)
        val fired = tracker.onPressureSample(first.generation, 811.35f, 0.45f, 1080L)
        assertTrue(fired is BarometerPressTracker.Action.FireTrigger)

        // Default 1100ms cooldown still blocks at +600ms
        assertEquals(
            BarometerPressTracker.Action.None,
            tracker.onTouch(BarometerPressTracker.ACTION_DOWN, 1, 560f, 1200f, screenW, screenH, excludeBottom, slop, 1680L)
        )
        // Multi-collect 520ms override allows arming at +600ms
        val second = tracker.onTouch(
            actionMasked = BarometerPressTracker.ACTION_DOWN,
            pointerCount = 1,
            x = 560f,
            y = 1400f,
            screenW = screenW,
            screenH = screenH,
            bottomExcludePx = excludeBottom,
            slopPx = slop,
            nowMs = 1680L,
            cooldownOverrideMs = BarometerPressTracker.MULTI_COLLECT_COOLDOWN_MS
        )
        assertTrue("Expected StartSampling with multi-collect cooldown, got $second", second is BarometerPressTracker.Action.StartSampling)
    }

    @Test
    fun repressTrackerBlocksPrimaryArmAtInitialSpotUntilMovedAndResetsAfterPrimaryCollect() {
        val repress = BarometerRepressTracker()
        val initialDelay = repress.onSessionStarted(x = 540f, y = 1100f, nowMs = 1000L)
        // Holding still at Photo #1's exact coordinates must NOT arm primary repress (prevents false duplicate collect!)
        assertEquals(-1L, initialDelay)
        assertEquals(BarometerRepressTracker.Action.None, repress.checkStationaryArm(1600L))
        assertEquals(BarometerRepressTracker.Action.None, repress.checkStationaryArm(2200L))
        assertFalse(repress.isArmed())

        // Tiny jitter within relocationSlopPx (96px) still does NOT unlock primary repress
        assertEquals(
            BarometerRepressTracker.Action.None,
            repress.onPrimaryTouch(x = 570f, y = 1130f, slopPx = 66f, nowMs = 2250L, relocationSlopPx = 96f)
        )
        assertEquals(BarometerRepressTracker.Action.None, repress.checkStationaryArm(2450L))

        // Relocating primary finger to Photo #2 (> relocationSlopPx) unlocks primary stationary arming
        assertEquals(
            BarometerRepressTracker.Action.None,
            repress.onPrimaryTouch(x = 540f, y = 1420f, slopPx = 66f, nowMs = 2500L, relocationSlopPx = 96f)
        )
        assertTrue(repress.nextArmDelayMs(2500L) > 0L)
        val armed = repress.checkStationaryArm(2650L)
        assertTrue("Expected StartSampling after relocation + stillness, got $armed", armed is BarometerRepressTracker.Action.StartSampling)
        val gen = (armed as BarometerRepressTracker.Action.StartSampling).generation

        // Baseline -> PressProgress -> FireCollect
        assertEquals(BarometerRepressTracker.Action.None, repress.onPressureSample(gen, 810.50f, 0.45f, 2650L))
        val prog = repress.onPressureSample(gen, 811.05f, 0.45f, 2680L)
        assertTrue("Expected PressProgress on repress rise, got $prog", prog is BarometerRepressTracker.Action.PressProgress)
        val pRep = prog as BarometerRepressTracker.Action.PressProgress
        assertFalse(pRep.isSecondary)
        assertTrue(pRep.isInitial)
        assertEquals(540f, pRep.x, 0.01f)
        assertEquals(1420f, pRep.y, 0.01f)

        val fired = repress.onPressureSample(gen, 811.12f, 0.45f, 2710L)
        assertTrue("Expected FireCollect, got $fired", fired is BarometerRepressTracker.Action.FireCollect)
        val collect = fired as BarometerRepressTracker.Action.FireCollect
        assertFalse(collect.isSecondary)
        assertEquals(540f, collect.x, 0.01f)
        assertEquals(1420f, collect.y, 0.01f)
        assertFalse(repress.isArmed())

        // After primary collect at (540, 1420), holding still at that exact spot again does NOT re-arm!
        assertEquals(-1L, repress.nextArmDelayMs(3400L))
        assertEquals(BarometerRepressTracker.Action.None, repress.checkStationaryArm(3400L))
    }

    @Test
    fun repressTrackerSupportsSecondarySwipeWithoutFalseTriggerAndSecondaryFirmPress() {
        val repress = BarometerRepressTracker()
        repress.onSessionStarted(x = 500f, y = 1100f, nowMs = 1000L)

        // Secondary finger touches down after cooldown -> arms immediately anywhere (no primary move needed)
        val secArm = repress.onSecondaryDown(x = 320f, y = 900f, nowMs = 1700L)
        assertTrue(secArm is BarometerRepressTracker.Action.StartSampling)

        // Secondary finger scrolls screen (> 20px) -> disarms immediately so scroll never fires capture
        assertEquals(
            BarometerRepressTracker.Action.StopSampling,
            repress.onSecondaryMove(x = 320f, y = 840f, slopPx = 20f)
        )
        assertFalse(repress.isArmed())

        // Secondary swipe lifts (contentMayHaveMoved = true) -> unlocks primary stillness window for new Photo #2 under Finger 1
        assertEquals(
            BarometerRepressTracker.Action.None,
            repress.onSecondaryUp(500f, 1100f, nowMs = 2000L, contentMayHaveMoved = true)
        )
        assertEquals(BarometerRepressTracker.Action.None, repress.checkStationaryArm(2050L))
        val reArmedPrimary = repress.checkStationaryArm(2150L)
        assertTrue(reArmedPrimary is BarometerRepressTracker.Action.StartSampling)

        // Moving primary finger past slop disarms cleanly
        assertEquals(
            BarometerRepressTracker.Action.StopSampling,
            repress.onPrimaryTouch(x = 500f, y = 1300f, slopPx = 66f, nowMs = 2200L)
        )
        assertFalse(repress.isArmed())

        // Secondary finger firm press without swiping emits PressProgress then fires FireCollect(isSecondary = true)
        val secPress = repress.onSecondaryDown(x = 760f, y = 1420f, nowMs = 2400L)
        assertTrue(secPress is BarometerRepressTracker.Action.StartSampling)
        val secGen = (secPress as BarometerRepressTracker.Action.StartSampling).generation
        assertEquals(BarometerRepressTracker.Action.None, repress.onPressureSample(secGen, 810.40f, 0.45f, 2400L))
        val secProg = repress.onPressureSample(secGen, 810.98f, 0.45f, 2430L)
        assertTrue(secProg is BarometerRepressTracker.Action.PressProgress)
        assertTrue((secProg as BarometerRepressTracker.Action.PressProgress).isSecondary)
        val secFire = repress.onPressureSample(secGen, 811.06f, 0.45f, 2460L)
        assertTrue(secFire is BarometerRepressTracker.Action.FireCollect)
        val collect = secFire as BarometerRepressTracker.Action.FireCollect
        assertTrue(collect.isSecondary)
        assertEquals(760f, collect.x, 0.01f)
        assertEquals(1420f, collect.y, 0.01f)
    }

    @Test
    fun repressTrackerSecondaryTapWithoutSwipeDoesNotUnlockPrimaryStationaryAtInitialSpot() {
        val repress = BarometerRepressTracker()
        repress.onSessionStarted(x = 500f, y = 1100f, nowMs = 1000L)

        val secArm = repress.onSecondaryDown(x = 300f, y = 900f, nowMs = 1700L)
        assertTrue(secArm is BarometerRepressTracker.Action.StartSampling)
        // Secondary finger lifts without swiping (contentMayHaveMoved = false)
        assertEquals(
            BarometerRepressTracker.Action.StopSampling,
            repress.onSecondaryUp(500f, 1100f, nowMs = 1820L, contentMayHaveMoved = false)
        )
        // Primary finger still at Photo #1 -> must remain locked from primary stationary arm
        assertEquals(-1L, repress.nextArmDelayMs(2000L))
        assertEquals(BarometerRepressTracker.Action.None, repress.checkStationaryArm(2100L))
    }
}
