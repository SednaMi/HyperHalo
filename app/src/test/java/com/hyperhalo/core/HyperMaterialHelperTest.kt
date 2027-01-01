package com.hyperhalo.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class HyperMaterialHelperTest {

    @Test
    fun buildMiGlassParams_whenInactive_returnsDefault42BaseParams() {
        val snapshot = HyperMaterialHelper.SfgSnapshot(connected = false, softGlassEnabled = false)
        val params = HyperMaterialHelper.buildMiGlassParams(snapshot)

        assertEquals(HyperMaterialHelper.GLASS_PARAMS_SIZE, params.size)
        assertEquals(0.67f, params[0], 0.0001f)
        assertEquals(-0.02f, params[6], 0.0001f)
        assertEquals(0.10f, params[14], 0.0001f)
        assertEquals(72.0f, params[19], 0.0001f)
        assertEquals(0.0f, params[34], 0.0001f)
    }

    @Test
    fun buildMiGlassParams_whenActive_appliesMultiplicativeOffsetsAndSidebarBrightness() {
        val offsets = FloatArray(HyperMaterialHelper.GLASS_PARAMS_SIZE)
        offsets[6] = 40.0f   // masked on: -0.02 * (1 + 40/10) = -0.10f
        offsets[7] = -10.0f  // masked on: 0.30 * (1 - 10/10) = 0.0f
        offsets[8] = 99.0f   // masked off: bit 8 in 137438938367L (0x1FFFFFC4FFL)
        offsets[14] = -0.57f // masked on: 0.10 * (1 - 0.57/10) = 0.0943f

        val unified = HyperMaterialHelper.SfgSnapshot(
            connected = true,
            active = true,
            softGlassEnabled = true,
            materialActive = true,
            unifyEnabled = true,
            slotMask = HyperMaterialHelper.DEFAULT_SLOT_MASK,
            slotOffsets = offsets,
            sidebarBrightness = 0.0f,
            offsetSidePanel = 0.6f
        )

        val unifiedParams = HyperMaterialHelper.buildMiGlassParams(unified)
        assertEquals(-0.10f, unifiedParams[6], 0.0001f)
        assertEquals(0.0f, unifiedParams[7], 0.0001f)
        assertEquals(0.6f, unifiedParams[8], 0.0001f)
        assertEquals(0.0943f, unifiedParams[14], 0.0001f)
        assertEquals(0.6f, unifiedParams[34], 0.0001f)

        val nonUnified = unified.copy(unifyEnabled = false, sidebarBrightness = -0.15f)
        val nonUnifiedParams = HyperMaterialHelper.buildMiGlassParams(nonUnified)
        assertEquals(-0.15f, nonUnifiedParams[34], 0.0001f)
    }

    @Test
    fun computeScaledGlassRadii_scalesAndClampsCorrectly() {
        assertEquals(
            13 to 175,
            HyperMaterialHelper.computeScaledGlassRadii(
                baseSmall = 36,
                baseBig = 500,
                glassBlurPercent = 35,
                sfgEnabled = true
            )
        )
        assertEquals(
            0 to 0,
            HyperMaterialHelper.computeScaledGlassRadii(
                baseSmall = 36,
                baseBig = 500,
                glassBlurPercent = 0,
                sfgEnabled = true
            )
        )
        assertEquals(
            36 to 500,
            HyperMaterialHelper.computeScaledGlassRadii(
                baseSmall = 36,
                baseBig = 500,
                glassBlurPercent = 35,
                sfgEnabled = false
            )
        )
    }

    @Test
    fun computeBackgroundBlurRadiusPx_matchesHyperLightScale() {
        assertEquals(
            25,
            HyperMaterialHelper.computeBackgroundBlurRadiusPx(
                baseRadius = 100,
                backgroundBlurPercent = 25,
                sfgEnabled = true
            )
        )
        assertEquals(
            100,
            HyperMaterialHelper.computeBackgroundBlurRadiusPx(
                baseRadius = 100,
                backgroundBlurPercent = 25,
                sfgEnabled = false
            )
        )
    }

    @Test
    fun computeWindowBlurRadiusPx_scalesWithSfgSnapshot() {
        assertEquals(
            96,
            HyperMaterialHelper.computeWindowBlurRadiusPx(
                HyperMaterialHelper.SfgSnapshot(connected = false, softGlassEnabled = false)
            )
        )
        assertEquals(
            0,
            HyperMaterialHelper.computeWindowBlurRadiusPx(
                HyperMaterialHelper.SfgSnapshot(
                    connected = true,
                    softGlassEnabled = true,
                    glassBlurPercent = 0,
                    backgroundBlurPercent = 25
                )
            )
        )
        assertEquals(
            66,
            HyperMaterialHelper.computeWindowBlurRadiusPx(
                HyperMaterialHelper.SfgSnapshot(
                    connected = true,
                    softGlassEnabled = true,
                    glassBlurPercent = 35,
                    backgroundBlurPercent = 25
                )
            )
        )
    }

    @Test
    fun tuneReadablePanelGlassParams_increasesOpacityAndProtectsContrast() {
        val base = HyperMaterialHelper.DEFAULT_UNIFIED_BASE_PARAMS.clone()
        base[14] = 0.0943f
        base[34] = 0.6f

        val dark = HyperMaterialHelper.tuneReadablePanelGlassParams(base, isDark = true)
        assertEquals(0.34f, dark[14], 0.0001f)
        assertEquals(0.58f, dark[16], 0.0001f)
        assertEquals(0.15f, dark[34], 0.0001f)

        val light = HyperMaterialHelper.tuneReadablePanelGlassParams(base, isDark = false)
        assertEquals(0.30f, light[14], 0.0001f)
        assertEquals(0.52f, light[16], 0.0001f)
        assertEquals(0.60f, light[34], 0.0001f)

        val (small, big, bg) = HyperMaterialHelper.tuneReadablePanelBlurRadii(13, 175, 25)
        assertEquals(24, small)
        assertEquals(280, big)
        assertEquals(64, bg)
    }

    @Test
    fun tuneStockSoftGlassParams_brightensLightModeAndProtectsDarkMode() {
        val light = HyperMaterialHelper.tuneStockSoftGlassParams(
            HyperMaterialHelper.DEFAULT_UNIFIED_BASE_PARAMS,
            isDark = false
        )
        assertTrue(light[6] >= 0.14f)
        assertTrue(light[7] <= 0.05f)
        assertTrue(light[11] >= 0.94f)
        assertTrue(light[12] >= 0.95f)
        assertTrue(light[13] >= 0.98f)
        assertTrue(light[14] in 0.10f..0.24f)
        assertTrue(light[16] >= 0.36f)
        assertTrue(light[34] >= 0.28f)

        val brightDarkInput = HyperMaterialHelper.DEFAULT_UNIFIED_BASE_PARAMS.clone().apply {
            this[34] = 0.6f
        }
        val dark = HyperMaterialHelper.tuneStockSoftGlassParams(brightDarkInput, isDark = true)
        assertTrue(dark[34] <= 0.10f)
    }

    @Test
    fun shouldDeferPreAttachFallback_onlyWhenNativePassBlurConfirmedAndDetached() {
        assertTrue(
            HyperMaterialHelper.shouldDeferPreAttachFallback(
                miGlassSupported = true,
                passBlurAllowed = true,
                isAttached = false
            )
        )
        assertEquals(
            false,
            HyperMaterialHelper.shouldDeferPreAttachFallback(
                miGlassSupported = true,
                passBlurAllowed = null,
                isAttached = false
            )
        )
        assertEquals(
            false,
            HyperMaterialHelper.shouldDeferPreAttachFallback(
                miGlassSupported = true,
                passBlurAllowed = false,
                isAttached = false
            )
        )
        assertEquals(
            false,
            HyperMaterialHelper.shouldDeferPreAttachFallback(
                miGlassSupported = true,
                passBlurAllowed = true,
                isAttached = true
            )
        )
        assertEquals(
            false,
            HyperMaterialHelper.shouldDeferPreAttachFallback(
                miGlassSupported = false,
                passBlurAllowed = true,
                isAttached = false
            )
        )
    }

    @Test
    fun warmupHiddenAlpha_isNonZeroForSurfaceFlingerYetVisuallyInvisible() {
        assertTrue(HyperMaterialHelper.WARMUP_HIDDEN_ALPHA > 0f)
        assertEquals(0, kotlin.math.round(HyperMaterialHelper.WARMUP_HIDDEN_ALPHA * 255f).toInt())
    }

    @Test
    fun shouldProbePassBlur_neverProbedOrAllowed() {
        assertTrue(HyperMaterialHelper.shouldProbePassBlur(null, 0L, 0L))
        assertEquals(false, HyperMaterialHelper.shouldProbePassBlur(true, 0L, 1_000_000L))
    }

    @Test
    fun shouldProbePassBlur_failureRetriesOnlyAfterCooldown() {
        val failedAt = 10_000L
        val cooldown = HyperMaterialHelper.PASS_BLUR_RETRY_COOLDOWN_MS
        assertEquals(false, HyperMaterialHelper.shouldProbePassBlur(false, failedAt, failedAt + cooldown - 1))
        assertTrue(HyperMaterialHelper.shouldProbePassBlur(false, failedAt, failedAt + cooldown))
    }

    @Test
    fun isSystemModeCacheValid_respectsTtlAndMissingCache() {
        val ttl = HyperMaterialHelper.SYSTEM_MODE_CACHE_TTL_MS
        assertEquals(false, HyperMaterialHelper.isSystemModeCacheValid(false, 100L, 101L))
        assertTrue(HyperMaterialHelper.isSystemModeCacheValid(true, 100L, 100L + ttl - 1))
        assertEquals(false, HyperMaterialHelper.isSystemModeCacheValid(true, 100L, 100L + ttl))
        // Clock going backwards must not serve a stale value.
        assertEquals(false, HyperMaterialHelper.isSystemModeCacheValid(true, 500L, 100L))
    }

    @Test
    fun resolveEffectiveCardMaterial_handlesExplicitAndFollowModes() {
        assertEquals(
            HyperMaterialHelper.EffectiveCardMaterial.SOFT_GLASS,
            HyperMaterialHelper.resolveEffectiveCardMaterial(
                PortalPrefs.CARD_MATERIAL_FOLLOW, true, HyperMaterialHelper.SystemMaterialMode.LIGHT_FROSTED
            )
        )
        assertEquals(
            HyperMaterialHelper.EffectiveCardMaterial.LIGHT_FROSTED,
            HyperMaterialHelper.resolveEffectiveCardMaterial(
                PortalPrefs.CARD_MATERIAL_FOLLOW, false, HyperMaterialHelper.SystemMaterialMode.LIGHT_FROSTED
            )
        )
        assertEquals(
            HyperMaterialHelper.EffectiveCardMaterial.SOLID,
            HyperMaterialHelper.resolveEffectiveCardMaterial(
                PortalPrefs.CARD_MATERIAL_FOLLOW, false, HyperMaterialHelper.SystemMaterialMode.BLUR_DISABLED
            )
        )
        assertEquals(
            HyperMaterialHelper.EffectiveCardMaterial.SOFT_GLASS,
            HyperMaterialHelper.resolveEffectiveCardMaterial(
                PortalPrefs.CARD_MATERIAL_SOFT_GLASS, false, HyperMaterialHelper.SystemMaterialMode.BLUR_DISABLED
            )
        )
        assertEquals(
            HyperMaterialHelper.EffectiveCardMaterial.LIGHT_FROSTED,
            HyperMaterialHelper.resolveEffectiveCardMaterial(
                PortalPrefs.CARD_MATERIAL_LIGHT_FROSTED, true, HyperMaterialHelper.SystemMaterialMode.SOFT_GLASS
            )
        )
        assertEquals(
            HyperMaterialHelper.EffectiveCardMaterial.DARK_PILL,
            HyperMaterialHelper.resolveEffectiveCardMaterial(
                PortalPrefs.CARD_MATERIAL_DARK_PILL, true, HyperMaterialHelper.SystemMaterialMode.SOFT_GLASS
            )
        )
    }
}
