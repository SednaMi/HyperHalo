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
    fun firesOnSteadyHoldWithRealisticBmp5Spike() {
        val tracker = BarometerPressTracker()
        val start = down(tracker, nowMs = 1000L)
        assertTrue(tracker.isTracking())

        // Baseline sample (810.73 hPa from device BMP5)
        assertEquals(
            BarometerPressTracker.Action.None,
            tracker.onPressureSample(start.generation, 810.73f, 0.45f, 1000L)
        )
        // First rising sample above threshold (+0.54 hPa) -> requires confirmation or fast spike
        assertEquals(
            BarometerPressTracker.Action.None,
            tracker.onPressureSample(start.generation, 811.27f, 0.45f, 1040L)
        )
        // Second consecutive sample above threshold (+0.62 hPa) -> fires with anchor coords!
        val fire = tracker.onPressureSample(start.generation, 811.35f, 0.45f, 1080L)
        assertTrue(fire is BarometerPressTracker.Action.FireTrigger)
        val trigger = fire as BarometerPressTracker.Action.FireTrigger
        assertEquals(560f, trigger.anchorX, 0.01f)
        assertEquals(1200f, trigger.anchorY, 0.01f)
        assertFalse(tracker.isTracking())
    }

    @Test
    fun firesFastOnSharpSpikeAfterRisingSample() {
        val tracker = BarometerPressTracker()
        val start = down(tracker, nowMs = 1000L)

        assertEquals(
            BarometerPressTracker.Action.None,
            tracker.onPressureSample(start.generation, 810.70f, 0.45f, 1000L)
        )
        // Rising sample >= 0.35 * 0.45 (0.1575)
        assertEquals(
            BarometerPressTracker.Action.None,
            tracker.onPressureSample(start.generation, 810.95f, 0.45f, 1030L)
        )
        // Sharp spike >= 1.45 * 0.45 (0.6525)
        val fire = tracker.onPressureSample(start.generation, 811.45f, 0.45f, 1060L)
        assertTrue(fire is BarometerPressTracker.Action.FireTrigger)
        assertFalse(tracker.isTracking())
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

        // Glitch spike > 15 hPa ignored
        val gStart = down(tracker, nowMs = 1600L)
        assertEquals(BarometerPressTracker.Action.None, tracker.onPressureSample(gStart.generation, 810.0f, 0.45f, 1600L))
        assertEquals(BarometerPressTracker.Action.None, tracker.onPressureSample(gStart.generation, 840.0f, 0.45f, 1650L))
        assertEquals(BarometerPressTracker.Action.None, tracker.onPressureSample(gStart.generation, 845.0f, 0.45f, 1700L))
        assertTrue(tracker.isTracking())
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
    fun repressTrackerCollectsOnPrimaryStationaryFirmRepressAfterCooldown() {
        val repress = BarometerRepressTracker()
        val initialDelay = repress.onSessionStarted(x = 540f, y = 1100f, nowMs = 1000L)
        assertTrue(initialDelay >= repress.cooldownMs)

        // Still inside initial cooldown -> does not arm prematurely on residual Photo #1 pressure
        assertEquals(BarometerRepressTracker.Action.None, repress.checkStationaryArm(1300L))

        // After cooldown & stillness -> arms primary sampling
        val armed = repress.checkStationaryArm(1600L)
        assertTrue("Expected StartSampling, got $armed", armed is BarometerRepressTracker.Action.StartSampling)
        val gen = (armed as BarometerRepressTracker.Action.StartSampling).generation

        assertEquals(BarometerRepressTracker.Action.None, repress.onPressureSample(gen, 810.50f, 0.45f, 1600L))
        assertEquals(BarometerRepressTracker.Action.None, repress.onPressureSample(gen, 811.05f, 0.45f, 1630L))
        val fired = repress.onPressureSample(gen, 811.12f, 0.45f, 1660L)
        assertTrue("Expected FireCollect, got $fired", fired is BarometerRepressTracker.Action.FireCollect)
        val collect = fired as BarometerRepressTracker.Action.FireCollect
        assertFalse(collect.isSecondary)
        assertEquals(540f, collect.x, 0.01f)
        assertEquals(1100f, collect.y, 0.01f)
        assertFalse(repress.isArmed())
    }

    @Test
    fun repressTrackerSupportsSecondarySwipeWithoutFalseTriggerAndSecondaryFirmPress() {
        val repress = BarometerRepressTracker()
        repress.onSessionStarted(x = 500f, y = 1100f, nowMs = 1000L)

        // Secondary finger touches down after cooldown -> arms immediately
        val secArm = repress.onSecondaryDown(x = 320f, y = 900f, nowMs = 1700L)
        assertTrue(secArm is BarometerRepressTracker.Action.StartSampling)

        // Secondary finger scrolls screen (> 20px) -> disarms immediately so scroll never fires capture
        assertEquals(
            BarometerRepressTracker.Action.StopSampling,
            repress.onSecondaryMove(x = 320f, y = 840f, slopPx = 20f)
        )
        assertFalse(repress.isArmed())

        // Secondary lifts -> resets primary stillness window so user can re-press Photo #2 right under Finger 1
        assertEquals(BarometerRepressTracker.Action.None, repress.onSecondaryUp(500f, 1100f, nowMs = 2000L))
        assertEquals(BarometerRepressTracker.Action.None, repress.checkStationaryArm(2050L))
        val reArmedPrimary = repress.checkStationaryArm(2150L)
        assertTrue(reArmedPrimary is BarometerRepressTracker.Action.StartSampling)

        // Moving primary finger past slop disarms cleanly
        assertEquals(
            BarometerRepressTracker.Action.StopSampling,
            repress.onPrimaryTouch(x = 500f, y = 1300f, slopPx = 66f, nowMs = 2200L)
        )
        assertFalse(repress.isArmed())

        // Secondary finger firm press without swiping fires FireCollect(isSecondary = true)
        val secPress = repress.onSecondaryDown(x = 760f, y = 1420f, nowMs = 2400L)
        assertTrue(secPress is BarometerRepressTracker.Action.StartSampling)
        val secGen = (secPress as BarometerRepressTracker.Action.StartSampling).generation
        repress.onPressureSample(secGen, 810.40f, 0.45f, 2400L)
        repress.onPressureSample(secGen, 810.98f, 0.45f, 2430L)
        val secFire = repress.onPressureSample(secGen, 811.06f, 0.45f, 2460L)
        assertTrue(secFire is BarometerRepressTracker.Action.FireCollect)
        val collect = secFire as BarometerRepressTracker.Action.FireCollect
        assertTrue(collect.isSecondary)
        assertEquals(760f, collect.x, 0.01f)
        assertEquals(1420f, collect.y, 0.01f)
    }
}
