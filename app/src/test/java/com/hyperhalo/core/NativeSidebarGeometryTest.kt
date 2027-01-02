package com.hyperhalo.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class NativeSidebarGeometryTest {

    @Test
    fun isNativeSidebarWindow_matchesAllVerifiedHyperOsTitlesOnly() {
        for (title in listOf(
            "DockAssistantView",
            "VtbAssistantView",
            "FloatAssistantView",
            "ConversationAssistant",
            "DefaultAssistantView",
            "SecurityCenterGlobalDock"
        )) {
            assertTrue("Expected match for $title", NativeSidebarGeometry.isNativeSidebarWindow("com.miui.securitycenter", title))
        }
        assertTrue(
            NativeSidebarGeometry.isNativeSidebarWindow(
                packageName = "com.miui.securitycenter",
                title = "com.miui.securitycenter/.FloatingWindow",
                windowType = NativeSidebarGeometry.TYPE_SYSTEM_ALERT
            )
        )
        assertFalse(
            NativeSidebarGeometry.isNativeSidebarWindow(
                packageName = "com.miui.securitycenter",
                title = "DefaultAssistantView",
                windowType = NativeSidebarGeometry.TYPE_SIDEBAR_HANDLE
            )
        )
        assertFalse(NativeSidebarGeometry.isNativeSidebarWindow("com.miui.securitycenter", "SecurityCenterCarSickness"))
        assertFalse(NativeSidebarGeometry.isNativeSidebarWindow("com.android.systemui", "DockAssistantView"))
        assertFalse(NativeSidebarGeometry.isNativeSidebarWindow("com.miui.securitycenter", null))
    }

    @Test
    fun isExpandedSidebarRect_rejectsTinyHandleAndFullScreenContainer() {
        val screenW = 1120
        val screenH = 2436
        val density = 2.85f

        val expanded = NativeSidebarGeometry.ScreenRect(920, 420, 1100, 1520)
        assertTrue(NativeSidebarGeometry.isExpandedSidebarRect(expanded, screenW, screenH, density))

        val collapsedHandle = NativeSidebarGeometry.ScreenRect(1080, 500, 1120, 900)
        assertFalse(NativeSidebarGeometry.isExpandedSidebarRect(collapsedHandle, screenW, screenH, density))

        val fullScreen = NativeSidebarGeometry.ScreenRect(0, 0, 1120, 2436)
        assertFalse(NativeSidebarGeometry.isExpandedSidebarRect(fullScreen, screenW, screenH, density))
    }

    @Test
    fun parseSidebarBounds_supportsCommonAndroidRectFormats() {
        assertEquals(
            NativeSidebarGeometry.ScreenRect(0, 863, 9, 1051),
            NativeSidebarGeometry.parseSidebarBounds("""[{"l":0,"t":863,"r":9,"b":1051}]""")
        )
        assertEquals(
            NativeSidebarGeometry.ScreenRect(900, 400, 1100, 1500),
            NativeSidebarGeometry.parseSidebarBounds("Rect(900, 400 - 1100, 1500)")
        )
        assertEquals(
            NativeSidebarGeometry.ScreenRect(10, 300, 210, 1400),
            NativeSidebarGeometry.parseSidebarBounds("[10,300][210,1400]")
        )
        assertEquals(
            NativeSidebarGeometry.ScreenRect(12, 320, 198, 1380),
            NativeSidebarGeometry.parseSidebarBounds("12,320,198,1380")
        )
        assertNull(NativeSidebarGeometry.parseSidebarBounds(""))
        assertNull(NativeSidebarGeometry.parseSidebarBounds("invalid"))
        assertNull(NativeSidebarGeometry.parseSidebarBounds("Rect(500, 500 - 500, 600)"))
    }

    @Test
    fun computeTriggerPlacement_placesBelowNormallyAndFlipsAboveNearBottom() {
        val rightSidebar = NativeSidebarGeometry.ScreenRect(920, 400, 1100, 1400)
        val below = NativeSidebarGeometry.computeTriggerPlacement(
            sidebarRect = rightSidebar,
            screenW = 1120,
            screenH = 2436,
            buttonWidthPx = 180,
            buttonHeightPx = 150,
            gapPx = 28,
            topSafePx = 120,
            bottomSafePx = 100,
            edgeMarginPx = 20
        )
        assertEquals(PortalSide.RIGHT, below.side)
        assertFalse(below.placedAbove)
        assertEquals(1428, below.y)

        val lowLeftSidebar = NativeSidebarGeometry.ScreenRect(20, 1200, 200, 2300)
        val flipped = NativeSidebarGeometry.computeTriggerPlacement(
            sidebarRect = lowLeftSidebar,
            screenW = 1120,
            screenH = 2436,
            buttonWidthPx = 180,
            buttonHeightPx = 150,
            gapPx = 28,
            topSafePx = 120,
            bottomSafePx = 100,
            edgeMarginPx = 20
        )
        assertEquals(PortalSide.LEFT, flipped.side)
        assertTrue(flipped.placedAbove)
        assertEquals(1200 - 28 - 150, flipped.y)
        assertNotNull(flipped)
    }

    @Test
    fun resolveVisualSidebarRect_handlesFullWidthTurboLayoutAndSettingsFallback() {
        val screenW = 1120
        val screenH = 2436
        val density = 2.85f
        val leftHandle = NativeSidebarGeometry.ScreenRect(0, 863, 9, 1051)

        // Full-width TurboLayout container (1120px wide, 140..1593 tall) snaps to left pill
        val turbo = NativeSidebarGeometry.resolveVisualSidebarRect(
            windowFrame = NativeSidebarGeometry.ScreenRect(0, 140, 1120, 1593),
            windowType = NativeSidebarGeometry.TYPE_SYSTEM_ALERT,
            windowGravity = 0,
            handleBounds = leftHandle,
            dockLineLocation = 0,
            screenW = screenW,
            screenH = screenH,
            density = density
        )
        assertNotNull(turbo)
        turbo!!
        assertEquals(140, turbo.top)
        assertEquals(1593, turbo.bottom)
        assertTrue(turbo.centerX < screenW / 2)

        // Handle bar (type 2026) is always rejected
        val handleRejected = NativeSidebarGeometry.resolveVisualSidebarRect(
            windowFrame = NativeSidebarGeometry.ScreenRect(0, 800, 200, 1100),
            windowType = NativeSidebarGeometry.TYPE_SIDEBAR_HANDLE,
            windowGravity = 0,
            handleBounds = leftHandle,
            dockLineLocation = 0,
            screenW = screenW,
            screenH = screenH,
            density = density
        )
        assertNull(handleRejected)

        // Fallback with tool_box_show_state != 0 and no window frame uses handle/dockLineLocation
        val fallbackRight = NativeSidebarGeometry.resolveVisualSidebarRect(
            windowFrame = null,
            windowType = NativeSidebarGeometry.TYPE_SYSTEM_ALERT,
            windowGravity = 0,
            handleBounds = null,
            dockLineLocation = 1,
            screenW = screenW,
            screenH = screenH,
            density = density
        )
        assertNotNull(fallbackRight)
        assertTrue(fallbackRight!!.centerX > screenW / 2)

        val fallbackLeft = NativeSidebarGeometry.resolveVisualSidebarRect(
            windowFrame = null,
            windowType = NativeSidebarGeometry.TYPE_SYSTEM_ALERT,
            windowGravity = 0,
            handleBounds = leftHandle,
            dockLineLocation = 1,
            screenW = screenW,
            screenH = screenH,
            density = density
        )
        assertNotNull(fallbackLeft)
        assertTrue(fallbackLeft!!.centerX < screenW / 2)

        // Full-width TurboLayout with empty handleBounds honors recentEdgeSide for left/right swipe
        val edgeRight = NativeSidebarGeometry.resolveVisualSidebarRect(
            windowFrame = NativeSidebarGeometry.ScreenRect(0, 140, 1120, 1593),
            windowType = NativeSidebarGeometry.TYPE_SYSTEM_ALERT,
            windowGravity = 0,
            handleBounds = null,
            dockLineLocation = 0,
            screenW = screenW,
            screenH = screenH,
            density = density,
            recentEdgeSide = PortalSide.RIGHT
        )
        assertNotNull(edgeRight)
        assertTrue(edgeRight!!.centerX > screenW / 2)

        val edgeLeft = NativeSidebarGeometry.resolveVisualSidebarRect(
            windowFrame = NativeSidebarGeometry.ScreenRect(0, 140, 1120, 1593),
            windowType = NativeSidebarGeometry.TYPE_SYSTEM_ALERT,
            windowGravity = 0,
            handleBounds = null,
            dockLineLocation = 1,
            screenW = screenW,
            screenH = screenH,
            density = density,
            recentEdgeSide = PortalSide.LEFT
        )
        assertNotNull(edgeLeft)
        assertTrue(edgeLeft!!.centerX < screenW / 2)

        // recentEdgeSide overrides stale left handleBounds on full-width container
        val edgeRightOverStaleHandle = NativeSidebarGeometry.resolveVisualSidebarRect(
            windowFrame = NativeSidebarGeometry.ScreenRect(0, 140, 1120, 1593),
            windowType = NativeSidebarGeometry.TYPE_SYSTEM_ALERT,
            windowGravity = 0,
            handleBounds = leftHandle,
            dockLineLocation = 0,
            screenW = screenW,
            screenH = screenH,
            density = density,
            recentEdgeSide = PortalSide.RIGHT
        )
        assertNotNull(edgeRightOverStaleHandle)
        assertTrue(edgeRightOverStaleHandle!!.centerX > screenW / 2)
    }

    @Test
    fun resolveVisualSidebarRect_prefersTouchableRectUsesEdgeTouchYAndRejectsLandscape() {
        val screenW = 1120
        val screenH = 2436
        val density = 2.85f
        val staleHandle = NativeSidebarGeometry.ScreenRect(0, 400, 9, 580)
        val fullScreenFrame = NativeSidebarGeometry.ScreenRect(0, 0, screenW, screenH)
        val expandedTouchable = NativeSidebarGeometry.ScreenRect(900, 620, 1088, 1740)

        // Expanded touchableRect wins directly over full-screen windowFrame
        val fromTouchable = NativeSidebarGeometry.resolveVisualSidebarRect(
            windowFrame = fullScreenFrame,
            windowType = NativeSidebarGeometry.TYPE_SYSTEM_ALERT,
            windowGravity = 0,
            handleBounds = staleHandle,
            dockLineLocation = 0,
            screenW = screenW,
            screenH = screenH,
            density = density,
            touchableRect = expandedTouchable
        )
        assertEquals(expandedTouchable, fromTouchable)

        // Near-fullscreen container (> 78% height) uses recentEdgeTouchY instead of stale handleBounds.centerY
        val nearFullFrame = NativeSidebarGeometry.ScreenRect(0, 120, screenW, 2320)
        val anchored = NativeSidebarGeometry.resolveVisualSidebarRect(
            windowFrame = nearFullFrame,
            windowType = NativeSidebarGeometry.TYPE_SYSTEM_ALERT,
            windowGravity = 0,
            handleBounds = staleHandle,
            dockLineLocation = 0,
            screenW = screenW,
            screenH = screenH,
            density = density,
            recentEdgeSide = PortalSide.RIGHT,
            recentEdgeTouchY = 1220
        )
        assertNotNull(anchored)
        anchored!!
        assertTrue(anchored.centerX > screenW / 2)
        assertTrue("Expected centerY near 1220, got ${anchored.centerY}", kotlin.math.abs(anchored.centerY - 1220) < 20)

        // Landscape returns null
        assertNull(
            NativeSidebarGeometry.resolveVisualSidebarRect(
                windowFrame = expandedTouchable,
                windowType = NativeSidebarGeometry.TYPE_SYSTEM_ALERT,
                windowGravity = 0,
                handleBounds = null,
                dockLineLocation = 1,
                screenW = 2436,
                screenH = 1120,
                density = density
            )
        )
    }

    @Test
    fun selectBestSidebarRect_prefersNarrowPillOverFullWidthContainer() {
        val screenW = 1120
        val screenH = 2436
        val density = 2.85f
        val fullContainer = NativeSidebarGeometry.ScreenRect(0, 0, 1120, 2436)
        val widerPanel = NativeSidebarGeometry.ScreenRect(720, 500, 1100, 1500)
        val pill = NativeSidebarGeometry.ScreenRect(900, 520, 1088, 1600)

        val picked = NativeSidebarGeometry.selectBestSidebarRect(
            candidates = listOf(fullContainer, widerPanel, pill),
            screenW = screenW,
            screenH = screenH,
            density = density
        )
        assertEquals(pill, picked)

        val fallback = NativeSidebarGeometry.selectBestSidebarRect(
            candidates = listOf(fullContainer),
            screenW = screenW,
            screenH = screenH,
            density = density
        )
        assertEquals(fullContainer, fallback)
    }

    @Test
    fun resolveAndPlaceTrigger_flipsAboveWhenSidebarPulledNearBottom() {
        val screenW = 1120
        val screenH = 2436
        val density = 2.85f
        val fullContainer = NativeSidebarGeometry.ScreenRect(0, 0, screenW, screenH)

        val resolved = NativeSidebarGeometry.resolveVisualSidebarRect(
            windowFrame = fullContainer,
            windowType = NativeSidebarGeometry.TYPE_SYSTEM_ALERT,
            windowGravity = 0,
            handleBounds = null,
            dockLineLocation = 1,
            screenW = screenW,
            screenH = screenH,
            density = density,
            recentEdgeSide = PortalSide.RIGHT,
            recentEdgeTouchY = 2100
        )
        assertNotNull(resolved)
        resolved!!
        val hundredDpPx = (100f * density).toInt()
        assertTrue("Expected bottom > screenH - 100dp, got ${resolved.bottom}", resolved.bottom > screenH - hundredDpPx)

        val aboveGapPx = (12f * density).toInt()
        val placement = NativeSidebarGeometry.computeTriggerPlacement(
            sidebarRect = resolved,
            screenW = screenW,
            screenH = screenH,
            buttonWidthPx = (66f * density).toInt(),
            buttonHeightPx = (54f * density).toInt(),
            gapPx = (6f * density).toInt(),
            topSafePx = (48f * density).toInt(),
            bottomSafePx = (54f * density).toInt(),
            edgeMarginPx = (8f * density).toInt(),
            aboveGapPx = aboveGapPx
        )
        assertTrue("Expected trigger to flip above when sidebar is near bottom", placement.placedAbove)
        assertEquals(aboveGapPx, resolved.top - (placement.y + placement.height))
    }

    @Test
    fun resolveVisualSidebarRect_defaultStartGravityDoesNotOverrideRightHandleOrDockLoc() {
        val screenW = 1120
        val screenH = 2436
        val density = 2.85f
        val fullContainer = NativeSidebarGeometry.ScreenRect(0, 0, screenW, screenH)
        val rightHandle = NativeSidebarGeometry.ScreenRect(1110, 260, 1120, 480)

        for (gravity in listOf(0x00800033, 0x33)) {
            val viaHandle = NativeSidebarGeometry.resolveVisualSidebarRect(
                windowFrame = fullContainer,
                windowType = NativeSidebarGeometry.TYPE_SYSTEM_ALERT,
                windowGravity = gravity,
                handleBounds = rightHandle,
                dockLineLocation = 0,
                screenW = screenW,
                screenH = screenH,
                density = density,
                recentEdgeSide = null
            )
            assertNotNull(viaHandle)
            assertTrue("Expected RIGHT for gravity=$gravity with right handle, got $viaHandle", viaHandle!!.centerX > screenW / 2)

            val viaDock = NativeSidebarGeometry.resolveVisualSidebarRect(
                windowFrame = fullContainer,
                windowType = NativeSidebarGeometry.TYPE_SYSTEM_ALERT,
                windowGravity = gravity,
                handleBounds = null,
                dockLineLocation = 1,
                screenW = screenW,
                screenH = screenH,
                density = density,
                recentEdgeSide = null
            )
            assertNotNull(viaDock)
            assertTrue("Expected RIGHT for gravity=$gravity with dockLineLocation=1, got $viaDock", viaDock!!.centerX > screenW / 2)
        }
    }

    @Test
    fun parseAllAndSelectHandleBounds_picksMatchingSideAndClosestY() {
        val screenW = 1120
        val raw = """[{"l":0,"t":860,"r":10,"b":1080},{"l":1110,"t":240,"r":1120,"b":460},{"l":1110,"t":1200,"r":1120,"b":1420}]"""
        val all = NativeSidebarGeometry.parseAllSidebarBounds(raw)
        assertEquals(3, all.size)

        val pickedRightTop = NativeSidebarGeometry.selectHandleBounds(
            raw = raw,
            screenW = screenW,
            preferredSide = PortalSide.RIGHT,
            preferredY = 300,
            dockLineLocation = 0
        )
        assertEquals(NativeSidebarGeometry.ScreenRect(1110, 240, 1120, 460), pickedRightTop)

        val pickedByDockRight = NativeSidebarGeometry.selectHandleBounds(
            raw = raw,
            screenW = screenW,
            preferredSide = null,
            preferredY = null,
            dockLineLocation = 1
        )
        assertNotNull(pickedByDockRight)
        assertTrue(pickedByDockRight!!.centerX > screenW / 2)

        val pickedLeft = NativeSidebarGeometry.selectHandleBounds(
            raw = raw,
            screenW = screenW,
            preferredSide = PortalSide.LEFT,
            preferredY = null,
            dockLineLocation = 1
        )
        assertEquals(NativeSidebarGeometry.ScreenRect(0, 860, 10, 1080), pickedLeft)
    }

    @Test
    fun resolveVisualSidebarRect_collapsedLeftHandleDoesNotOverrideRightSwipe() {
        val screenW = 1120
        val screenH = 2436
        val density = 3.0f
        val collapsedLeftHandle = NativeSidebarGeometry.ScreenRect(0, 798, 91, 1117)

        val resolved = NativeSidebarGeometry.resolveVisualSidebarRect(
            windowFrame = collapsedLeftHandle,
            windowType = NativeSidebarGeometry.TYPE_SYSTEM_ALERT,
            windowGravity = 0,
            handleBounds = null,
            dockLineLocation = 0,
            screenW = screenW,
            screenH = screenH,
            density = density,
            recentEdgeSide = PortalSide.RIGHT,
            recentEdgeTouchY = 500
        )
        assertNotNull(resolved)
        assertTrue(
            "Expected RIGHT when right-swiped despite collapsed left handle $collapsedLeftHandle, got $resolved",
            resolved!!.centerX > screenW / 2
        )
    }

    @Test
    fun isCompactLandscape_distinguishesPhoneLandscapeFromFoldableAndTablet() {
        // Portrait phone -> false
        assertFalse(NativeSidebarGeometry.isCompactLandscape(1120, 2436, 2.85f))
        // Compact landscape phone (shortest ~393dp < 600dp) -> true
        assertTrue(NativeSidebarGeometry.isCompactLandscape(2436, 1120, 2.85f))
        // Unfolded foldable (e.g. 2160x1916 @ 2.75, shortest ~696dp >= 600dp) -> false
        assertFalse(NativeSidebarGeometry.isCompactLandscape(2160, 1916, 2.75f))
        // Tablet landscape (e.g. 2880x1800 @ 2.5, shortest 720dp >= 600dp) -> false
        assertFalse(NativeSidebarGeometry.isCompactLandscape(2880, 1800, 2.5f))
    }

    @Test
    fun resolveVisualSidebarRect_allowsUnfoldedFoldableAndTabletLandscape() {
        // Unfolded foldable (shortest ~696dp)
        val foldW = 2160
        val foldH = 1916
        val foldDensity = 2.75f
        val foldPill = NativeSidebarGeometry.ScreenRect(1940, 400, 2130, 1420)
        val foldResolved = NativeSidebarGeometry.resolveVisualSidebarRect(
            windowFrame = foldPill,
            windowType = NativeSidebarGeometry.TYPE_SYSTEM_ALERT,
            windowGravity = 0,
            handleBounds = null,
            dockLineLocation = 1,
            screenW = foldW,
            screenH = foldH,
            density = foldDensity
        )
        assertEquals(foldPill, foldResolved)

        // Tablet landscape (shortest 720dp)
        val tabW = 2880
        val tabH = 1800
        val tabDensity = 2.5f
        val tabPill = NativeSidebarGeometry.ScreenRect(20, 360, 210, 1340)
        val tabResolved = NativeSidebarGeometry.resolveVisualSidebarRect(
            windowFrame = tabPill,
            windowType = NativeSidebarGeometry.TYPE_SYSTEM_ALERT,
            windowGravity = 0,
            handleBounds = null,
            dockLineLocation = 0,
            screenW = tabW,
            screenH = tabH,
            density = tabDensity
        )
        assertEquals(tabPill, tabResolved)
    }

    @Test
    fun isRectNearSame_checksToleranceAcrossAllEdges() {
        val base = NativeSidebarGeometry.ScreenRect(900, 400, 1090, 1500)
        assertTrue(NativeSidebarGeometry.isRectNearSame(base, base))
        assertTrue(
            NativeSidebarGeometry.isRectNearSame(
                base,
                NativeSidebarGeometry.ScreenRect(903, 397, 1093, 1503),
                tolerancePx = 3
            )
        )
        assertFalse(
            NativeSidebarGeometry.isRectNearSame(
                base,
                NativeSidebarGeometry.ScreenRect(900, 400, 1090, 1504),
                tolerancePx = 3
            )
        )
        assertFalse(NativeSidebarGeometry.isRectNearSame(null, base))
        assertFalse(NativeSidebarGeometry.isRectNearSame(base, null))
        assertFalse(NativeSidebarGeometry.isRectNearSame(null, null))
    }

    @Test
    fun unionRects_handlesNullAndMergesDisjointBounds() {
        val a = NativeSidebarGeometry.ScreenRect(900, 400, 1080, 900)
        val b = NativeSidebarGeometry.ScreenRect(910, 1100, 1095, 1480)
        assertNull(NativeSidebarGeometry.unionRects(null, null))
        assertEquals(a, NativeSidebarGeometry.unionRects(a, null))
        assertEquals(b, NativeSidebarGeometry.unionRects(null, b))
        assertEquals(
            NativeSidebarGeometry.ScreenRect(900, 400, 1095, 1480),
            NativeSidebarGeometry.unionRects(a, b)
        )
    }

    @Test
    fun computeApproxSidebarGraceMs_givesExactHookEnoughTime() {
        assertEquals(600L, NativeSidebarGeometry.computeApproxSidebarGraceMs(hasReceivedViewExact = true, wmsNarrow = true))
        assertEquals(600L, NativeSidebarGeometry.computeApproxSidebarGraceMs(hasReceivedViewExact = true, wmsNarrow = false))
        assertEquals(360L, NativeSidebarGeometry.computeApproxSidebarGraceMs(hasReceivedViewExact = false, wmsNarrow = true))
        assertEquals(480L, NativeSidebarGeometry.computeApproxSidebarGraceMs(hasReceivedViewExact = false, wmsNarrow = false))
    }

    @Test
    fun shouldAcceptApproxSidebarUpdate_blocksPostExactAndNarrowDowngrades() {
        assertFalse(
            NativeSidebarGeometry.shouldAcceptApproxSidebarUpdate(
                currentSessionHasExact = true,
                lastExactMs = 1000L,
                nowMs = 5000L,
                currentIsNarrow = false,
                incomingIsNarrow = true,
                currentAgeMs = 4000L
            )
        )
        assertFalse(
            NativeSidebarGeometry.shouldAcceptApproxSidebarUpdate(
                currentSessionHasExact = false,
                lastExactMs = 2000L,
                nowMs = 3400L,
                currentIsNarrow = false,
                incomingIsNarrow = true,
                currentAgeMs = 800L
            )
        )
        assertFalse(
            NativeSidebarGeometry.shouldAcceptApproxSidebarUpdate(
                currentSessionHasExact = false,
                lastExactMs = 0L,
                nowMs = 1000L,
                currentIsNarrow = true,
                incomingIsNarrow = false,
                currentAgeMs = 250L
            )
        )
        assertTrue(
            NativeSidebarGeometry.shouldAcceptApproxSidebarUpdate(
                currentSessionHasExact = false,
                lastExactMs = 0L,
                nowMs = 1000L,
                currentIsNarrow = false,
                incomingIsNarrow = true,
                currentAgeMs = 100L
            )
        )
        assertTrue(
            NativeSidebarGeometry.shouldAcceptApproxSidebarUpdate(
                currentSessionHasExact = false,
                lastExactMs = 0L,
                nowMs = 1000L,
                currentIsNarrow = true,
                incomingIsNarrow = false,
                currentAgeMs = 650L
            )
        )
    }

    @Test
    fun isCollapsedToolboxButtonRect_acceptsCompactEdgeButtonAndRejectsThinSwipeStripOrLandscape() {
        val screenW = 1120
        val screenH = 2436
        val density = 3.0f
        val compactBtn = NativeSidebarGeometry.ScreenRect(960, 1200, 1104, 1344) // 48x48dp near right edge
        val thinSwipeBar = NativeSidebarGeometry.ScreenRect(1080, 1100, 1120, 1300) // 13x66dp
        val centeredIcon = NativeSidebarGeometry.ScreenRect(450, 1200, 600, 1350) // not near edge

        assertTrue(NativeSidebarGeometry.isCollapsedToolboxButtonRect(compactBtn, screenW, screenH, density))
        assertTrue(NativeSidebarGeometry.isVisibleSidebarOrCollapsedToolboxRect(compactBtn, screenW, screenH, density))
        assertFalse(NativeSidebarGeometry.isCollapsedToolboxButtonRect(thinSwipeBar, screenW, screenH, density))
        assertFalse(NativeSidebarGeometry.isCollapsedToolboxButtonRect(centeredIcon, screenW, screenH, density))
        assertFalse(NativeSidebarGeometry.isCollapsedToolboxButtonRect(compactBtn, 2436, 1120, density))
    }

    @Test
    fun resolveTriggerButtonVisualSpec_matchesSquircleProportionAndCornerRadiusBounds() {
        val density = 3.0f
        // Expanded HyperOS sidebar (~69dp wide) clamps cleanly to max 64dp squircle companion tile
        val expanded = NativeSidebarGeometry.resolveTriggerButtonVisualSpec(
            sidebarWidthPx = (69f * density).toInt(),
            density = density
        )
        assertEquals((64f * density).toInt(), expanded.widthPx)
        assertTrue("Expected slightly compact squircle height <= width, got ${expanded.heightPx} vs ${expanded.widthPx}", expanded.heightPx in (48f * density).toInt()..(58f * density).toInt())
        assertTrue("Expected squircle corner radius in 16..22dp (not a full circle), got ${expanded.cornerRadiusPx / density}dp",
            expanded.cornerRadiusPx >= 16f * density && expanded.cornerRadiusPx <= 22f * density && expanded.cornerRadiusPx < minOf(expanded.widthPx, expanded.heightPx) * 0.48f)
        assertTrue("Expected balanced icon size 26..28dp, got ${expanded.iconSizePx / density}dp",
            expanded.iconSizePx in (26f * density).toInt()..(28f * density).toInt())
        assertEquals((6f * density).toInt(), expanded.gapBelowPx)
        assertEquals((8f * density).toInt(), expanded.gapAbovePx)

        // Collapsed toolbox button (~48dp wide) clamps cleanly to min 50dp width
        val collapsed = NativeSidebarGeometry.resolveTriggerButtonVisualSpec(
            sidebarWidthPx = (48f * density).toInt(),
            density = density
        )
        assertEquals((50f * density).toInt(), collapsed.widthPx)
        assertEquals((48f * density).toInt(), collapsed.heightPx)
        assertTrue(collapsed.cornerRadiusPx in (16f * density)..(22f * density))
        assertTrue(collapsed.widthPx < expanded.widthPx)

        // Mid-sized sidebar (~58dp wide) tracks sidebar width directly
        val mid = NativeSidebarGeometry.resolveTriggerButtonVisualSpec(
            sidebarWidthPx = (58f * density).toInt(),
            density = density
        )
        assertEquals((58f * density).toInt(), mid.widthPx)
        assertEquals(
            NativeSidebarGeometry.computeTriggerCornerRadiusPx(mid.widthPx, mid.heightPx, density),
            mid.cornerRadiusPx,
            0.01f
        )
    }
}
