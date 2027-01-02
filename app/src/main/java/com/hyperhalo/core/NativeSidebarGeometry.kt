package com.hyperhalo.core

import kotlin.math.roundToInt

/**
 * Pure Kotlin geometry and identification helpers for HyperOS 4 native sidebars / toolboxes.
 */
object NativeSidebarGeometry {

    const val SECURITY_CENTER_PKG = "com.miui.securitycenter"
    const val TYPE_SYSTEM_ALERT = 2003
    const val TYPE_SIDEBAR_HANDLE = 2026
    const val LARGE_SCREEN_MIN_SHORTEST_DP = 600f

    val NATIVE_SIDEBAR_TITLES: Set<String> = setOf(
        "DockAssistantView",
        "VtbAssistantView",
        "FloatAssistantView",
        "ConversationAssistant",
        "DefaultAssistantView",
        "SecurityCenterGlobalDock"
    )

    private val jsonBoundsRegex = Regex(""""l"\s*:\s*(-?\d+)\s*,\s*"t"\s*:\s*(-?\d+)\s*,\s*"r"\s*:\s*(-?\d+)\s*,\s*"b"\s*:\s*(-?\d+)""")
    private val rectFnRegex = Regex("""Rect\(\s*(-?\d+)\s*,\s*(-?\d+)\s*-\s*(-?\d+)\s*,\s*(-?\d+)\s*\)""")
    private val bracketRectRegex = Regex("""\[\s*(-?\d+)\s*,\s*(-?\d+)\s*\]\s*\[\s*(-?\d+)\s*,\s*(-?\d+)\s*\]""")
    private val csvRectRegex = Regex("""^\s*(-?\d+)\s*,\s*(-?\d+)\s*,\s*(-?\d+)\s*,\s*(-?\d+)\s*$""")

    data class ScreenRect(
        val left: Int,
        val top: Int,
        val right: Int,
        val bottom: Int
    ) {
        val width: Int get() = right - left
        val height: Int get() = bottom - top
        val centerX: Int get() = (left + right) / 2
        val centerY: Int get() = (top + bottom) / 2
    }

    data class TriggerPlacement(
        val x: Int,
        val y: Int,
        val width: Int,
        val height: Int,
        val side: PortalSide,
        val placedAbove: Boolean
    )

    data class TriggerVisualSpec(
        val widthPx: Int,
        val heightPx: Int,
        val cornerRadiusPx: Float,
        val iconSizePx: Int,
        val badgeInsetTopPx: Int,
        val badgeInsetEndPx: Int,
        val gapBelowPx: Int,
        val gapAbovePx: Int
    )

    /**
     * Resolves sleek squircle/rounded-square companion dimensions matching HyperOS native sidebar
     * visual rhythm (both expanded sidebar pill and collapsed toolbox button).
     */
    fun resolveTriggerButtonVisualSpec(
        sidebarWidthPx: Int,
        density: Float
    ): TriggerVisualSpec {
        val safeDensity = density.takeIf { it > 0f } ?: 1f
        val minW = (50f * safeDensity).roundToInt()
        val maxW = (64f * safeDensity).roundToInt()
        val rawW = if (sidebarWidthPx > 0) sidebarWidthPx else (58f * safeDensity).roundToInt()
        val widthPx = rawW.coerceIn(minW, maxW)
        val minH = (48f * safeDensity).roundToInt()
        val maxH = (58f * safeDensity).roundToInt()
        val heightPx = (widthPx * 0.90f).roundToInt().coerceIn(minH, maxH)
        val cornerRadiusPx = computeTriggerCornerRadiusPx(widthPx, heightPx, safeDensity)
        val iconSizePx = (minOf(widthPx, heightPx) * 0.50f).roundToInt()
            .coerceIn((26f * safeDensity).roundToInt(), (28f * safeDensity).roundToInt())
        val badgeInsetTopPx = (5f * safeDensity).roundToInt().coerceAtLeast(2)
        val badgeInsetEndPx = (5f * safeDensity).roundToInt().coerceAtLeast(2)
        val gapBelowPx = (6f * safeDensity).roundToInt().coerceAtLeast(1)
        val gapAbovePx = (8f * safeDensity).roundToInt().coerceAtLeast(1)
        return TriggerVisualSpec(
            widthPx = widthPx,
            heightPx = heightPx,
            cornerRadiusPx = cornerRadiusPx,
            iconSizePx = iconSizePx,
            badgeInsetTopPx = badgeInsetTopPx,
            badgeInsetEndPx = badgeInsetEndPx,
            gapBelowPx = gapBelowPx,
            gapAbovePx = gapAbovePx
        )
    }

    /**
     * Continuous squircle corner radius (`min(width, height) * 0.34f`, clamped to `16..22dp`
     * matching `OverlayDesignTokens.PANEL_RADIUS_DP` aesthetics, never a full circle).
     */
    fun computeTriggerCornerRadiusPx(
        widthPx: Int,
        heightPx: Int,
        density: Float
    ): Float {
        val safeDensity = density.takeIf { it > 0f } ?: 1f
        val minSide = minOf(widthPx, heightPx).coerceAtLeast(1).toFloat()
        val minR = 16f * safeDensity
        val maxR = 22f * safeDensity
        return (minSide * 0.34f).coerceIn(minR, maxR).coerceAtMost(minSide * 0.46f)
    }

    fun isNativeSidebarWindow(
        packageName: String?,
        title: String?,
        windowType: Int = -1
    ): Boolean {
        if (packageName != SECURITY_CENTER_PKG || windowType == TYPE_SIDEBAR_HANDLE) return false
        if (title.isNullOrBlank()) return false
        val cleanTitle = title.trim()
        return cleanTitle in NATIVE_SIDEBAR_TITLES ||
            NATIVE_SIDEBAR_TITLES.any { cleanTitle.endsWith(it) } ||
            (windowType == TYPE_SYSTEM_ALERT && cleanTitle.contains("FloatingWindow", ignoreCase = true))
    }

    fun isExpandedSidebarRect(
        rect: ScreenRect,
        screenW: Int,
        screenH: Int,
        density: Float
    ): Boolean {
        if (screenW <= 0 || screenH <= 0 || density <= 0f) return false
        val minW = (44f * density).toInt()
        val maxW = (screenW * 0.65f).toInt()
        val minH = (120f * density).toInt()
        val maxH = (screenH * 0.90f).toInt()
        return rect.width in minW..maxW && rect.height in minH..maxH
    }

    /**
     * HyperOS OS4.0.100.4+ beta collapses the video/game toolbox into a single small
     * edge-anchored button before expanding its secondary menu.
     */
    fun isCollapsedToolboxButtonRect(
        rect: ScreenRect,
        screenW: Int,
        screenH: Int,
        density: Float
    ): Boolean {
        if (screenW <= 0 || screenH <= 0 || density <= 0f) return false
        if (isCompactLandscape(screenW, screenH, density)) return false
        val minDim = (36f * density).toInt()
        val maxDim = (120f * density).toInt()
        val edgeTol = (48f * density).toInt()
        val nearLeft = rect.left in -edgeTol..edgeTol
        val nearRight = (screenW - rect.right) in -edgeTol..edgeTol
        return rect.width in minDim..maxDim &&
            rect.height in minDim..maxDim &&
            (nearLeft || nearRight) &&
            rect.top >= 0 &&
            rect.bottom <= screenH + edgeTol
    }

    fun isVisibleSidebarOrCollapsedToolboxRect(
        rect: ScreenRect,
        screenW: Int,
        screenH: Int,
        density: Float
    ): Boolean = isExpandedSidebarRect(rect, screenW, screenH, density) ||
        isCollapsedToolboxButtonRect(rect, screenW, screenH, density)

    fun parseSidebarBounds(raw: String?): ScreenRect? {
        val text = raw?.trim().orEmpty()
        if (text.isEmpty()) return null
        val match = jsonBoundsRegex.find(text)
            ?: rectFnRegex.find(text)
            ?: bracketRectRegex.find(text)
            ?: csvRectRegex.find(text)
            ?: return null
        val l = match.groupValues[1].toIntOrNull() ?: return null
        val t = match.groupValues[2].toIntOrNull() ?: return null
        val r = match.groupValues[3].toIntOrNull() ?: return null
        val b = match.groupValues[4].toIntOrNull() ?: return null
        if (r <= l || b <= t) return null
        return ScreenRect(l, t, r, b)
    }

    fun parseAllSidebarBounds(raw: String?): List<ScreenRect> {
        val text = raw?.trim().orEmpty()
        if (text.isEmpty()) return emptyList()
        val jsonMatches = jsonBoundsRegex.findAll(text).mapNotNull { match ->
            val l = match.groupValues[1].toIntOrNull() ?: return@mapNotNull null
            val t = match.groupValues[2].toIntOrNull() ?: return@mapNotNull null
            val r = match.groupValues[3].toIntOrNull() ?: return@mapNotNull null
            val b = match.groupValues[4].toIntOrNull() ?: return@mapNotNull null
            if (r <= l || b <= t) null else ScreenRect(l, t, r, b)
        }.toList()
        if (jsonMatches.isNotEmpty()) return jsonMatches
        return listOfNotNull(parseSidebarBounds(text))
    }

    fun selectHandleBounds(
        raw: String?,
        screenW: Int,
        preferredSide: PortalSide? = null,
        preferredY: Int? = null,
        dockLineLocation: Int = 0
    ): ScreenRect? {
        val rects = parseAllSidebarBounds(raw)
        if (rects.isEmpty()) return null
        if (rects.size == 1) return rects.first()
        if (preferredSide != null && screenW > 0) {
            val sideMatches = rects.filter { rect ->
                val isLeft = rect.centerX < screenW / 2
                if (preferredSide == PortalSide.LEFT) isLeft else !isLeft
            }
            if (sideMatches.isNotEmpty()) {
                return if (preferredY != null) {
                    sideMatches.minByOrNull { kotlin.math.abs(it.centerY - preferredY) }
                } else {
                    sideMatches.first()
                }
            }
        }
        if (preferredY != null) {
            return rects.minByOrNull { kotlin.math.abs(it.centerY - preferredY) }
        }
        if (screenW > 0) {
            val wantRight = dockLineLocation == 1
            val dockMatches = rects.filter { rect ->
                val isRight = rect.centerX >= screenW / 2
                isRight == wantRight
            }
            if (dockMatches.isNotEmpty()) return dockMatches.first()
        }
        return rects.first()
    }

    fun selectBestSidebarRect(
        candidates: List<ScreenRect>,
        screenW: Int,
        screenH: Int,
        density: Float
    ): ScreenRect? {
        if (candidates.isEmpty() || screenW <= 0 || screenH <= 0 || density <= 0f) return null
        val targetPillW = (69f * density).toInt()
        val expanded = candidates.filter { isExpandedSidebarRect(it, screenW, screenH, density) }
        if (expanded.isNotEmpty()) {
            return expanded.minByOrNull { kotlin.math.abs(it.width - targetPillW) }
        }
        return candidates.firstOrNull { it.width > 0 && it.height > 0 }
    }

    fun isCompactLandscape(screenW: Int, screenH: Int, density: Float): Boolean {
        if (screenW <= 0 || screenH <= 0 || density <= 0f) return false
        if (screenW <= screenH) return false
        val shortestDp = minOf(screenW, screenH) / density
        return shortestDp < LARGE_SCREEN_MIN_SHORTEST_DP
    }

    fun resolveVisualSidebarRect(
        windowFrame: ScreenRect?,
        windowType: Int,
        windowGravity: Int,
        handleBounds: ScreenRect?,
        dockLineLocation: Int,
        screenW: Int,
        screenH: Int,
        density: Float,
        recentEdgeSide: PortalSide? = null,
        touchableRect: ScreenRect? = null,
        recentEdgeTouchY: Int? = null
    ): ScreenRect? {
        if (screenW <= 0 || screenH <= 0 || density <= 0f || windowType == TYPE_SIDEBAR_HANDLE) {
            return null
        }
        // Compact phone landscape game/video mode: never popup to avoid disturbing the game/video toolbox.
        // Large-screen devices (unfolded foldables / tablets, shortest side >= 600dp) remain enabled.
        if (isCompactLandscape(screenW, screenH, density)) {
            return null
        }
        if (touchableRect != null && isExpandedSidebarRect(touchableRect, screenW, screenH, density)) {
            return touchableRect
        }
        if (windowFrame != null && isExpandedSidebarRect(windowFrame, screenW, screenH, density)) {
            return windowFrame
        }

        val minNarrowW = (44f * density).toInt()
        val maxNarrowW = (screenW * 0.65f).toInt()
        val minNarrowH = (120f * density).toInt()
        val side = when {
            touchableRect != null && touchableRect.width in minNarrowW..maxNarrowW && touchableRect.height >= minNarrowH ->
                if (touchableRect.centerX < screenW / 2) PortalSide.LEFT else PortalSide.RIGHT
            windowFrame != null && windowFrame.width in minNarrowW..maxNarrowW && windowFrame.height >= minNarrowH ->
                if (windowFrame.centerX < screenW / 2) PortalSide.LEFT else PortalSide.RIGHT
            recentEdgeSide != null -> recentEdgeSide
            (windowGravity and 0x07) == 0x05 -> PortalSide.RIGHT
            handleBounds != null ->
                if (handleBounds.centerX < screenW / 2) PortalSide.LEFT else PortalSide.RIGHT
            dockLineLocation == 1 -> PortalSide.RIGHT
            (windowGravity and 0x07) == 0x03 -> PortalSide.LEFT
            else -> PortalSide.LEFT
        }

        val pillW = (69f * density).toInt().coerceIn(1, (screenW / 3).coerceAtLeast(1))
        val edgeMargin = (11f * density).toInt()
        val left = if (side == PortalSide.LEFT) {
            edgeMargin
        } else {
            (screenW - edgeMargin - pillW).coerceAtLeast(edgeMargin)
        }
        val right = (left + pillW).coerceAtMost(screenW)

        val minH = (120f * density).toInt()
        val maxH = (screenH * 0.90f).toInt()
        val maxWideContainerH = (screenH * 0.78f).toInt()
        val top: Int
        val bottom: Int
        if (touchableRect != null && touchableRect.height in minH..maxH) {
            top = touchableRect.top
            bottom = touchableRect.bottom
        } else if (windowFrame != null && windowFrame.height in minH..maxWideContainerH) {
            top = windowFrame.top
            bottom = windowFrame.bottom
        } else {
            val estH = (492f * density).toInt().coerceIn(minH, (screenH * 0.64f).toInt().coerceAtLeast(minH))
            val anchorY = recentEdgeTouchY ?: handleBounds?.centerY ?: (screenH * 0.44f).toInt()
            val topSafe = (48f * density).toInt()
            val bottomSafe = (28f * density).toInt()
            top = (anchorY - estH / 2).coerceIn(topSafe, (screenH - bottomSafe - estH).coerceAtLeast(topSafe))
            bottom = (top + estH).coerceAtMost((screenH - bottomSafe).coerceAtLeast(top + 1))
        }
        if (right <= left || bottom <= top) return null
        return ScreenRect(left, top, right, bottom)
    }

    fun isRectNearSame(
        a: ScreenRect?,
        b: ScreenRect?,
        tolerancePx: Int = 3
    ): Boolean {
        if (a == null || b == null) return false
        val tol = tolerancePx.coerceAtLeast(0)
        return kotlin.math.abs(a.left - b.left) <= tol &&
            kotlin.math.abs(a.top - b.top) <= tol &&
            kotlin.math.abs(a.right - b.right) <= tol &&
            kotlin.math.abs(a.bottom - b.bottom) <= tol
    }

    fun unionRects(a: ScreenRect?, b: ScreenRect?): ScreenRect? {
        if (a == null) return b
        if (b == null) return a
        return ScreenRect(
            left = minOf(a.left, b.left),
            top = minOf(a.top, b.top),
            right = maxOf(a.right, b.right),
            bottom = maxOf(a.bottom, b.bottom)
        )
    }

    fun computeApproxSidebarGraceMs(
        hasReceivedViewExact: Boolean,
        wmsNarrow: Boolean
    ): Long = when {
        hasReceivedViewExact -> 600L
        wmsNarrow -> 360L
        else -> 480L
    }

    fun shouldAcceptApproxSidebarUpdate(
        currentSessionHasExact: Boolean,
        lastExactMs: Long,
        nowMs: Long,
        currentIsNarrow: Boolean,
        incomingIsNarrow: Boolean,
        currentAgeMs: Long
    ): Boolean {
        if (currentSessionHasExact) return false
        if (lastExactMs > 0L && (nowMs - lastExactMs) < 1500L) return false
        if (currentIsNarrow && !incomingIsNarrow && currentAgeMs in 0L..600L) return false
        return true
    }

    fun computeTriggerPlacement(
        sidebarRect: ScreenRect,
        screenW: Int,
        screenH: Int,
        buttonWidthPx: Int,
        buttonHeightPx: Int,
        gapPx: Int,
        topSafePx: Int,
        bottomSafePx: Int,
        edgeMarginPx: Int,
        aboveGapPx: Int = gapPx
    ): TriggerPlacement {
        val safeBtnW = buttonWidthPx.coerceAtLeast(1)
        val safeBtnH = buttonHeightPx.coerceAtLeast(1)
        val side = if (sidebarRect.centerX < screenW / 2) PortalSide.LEFT else PortalSide.RIGHT
        val maxLeft = (screenW - edgeMarginPx - safeBtnW).coerceAtLeast(edgeMarginPx)
        val x = (sidebarRect.centerX - safeBtnW / 2).coerceIn(edgeMarginPx, maxLeft)

        val belowY = sidebarRect.bottom + gapPx
        val maxBelowBottom = screenH - bottomSafePx
        val spaceBelow = maxBelowBottom - belowY
        val spaceAbove = sidebarRect.top - aboveGapPx - topSafePx
        return if (belowY + safeBtnH <= maxBelowBottom || (spaceAbove < safeBtnH && spaceBelow >= spaceAbove)) {
            TriggerPlacement(
                x = x,
                y = belowY.coerceIn(topSafePx, (maxBelowBottom - safeBtnH).coerceAtLeast(topSafePx)),
                width = safeBtnW,
                height = safeBtnH,
                side = side,
                placedAbove = false
            )
        } else {
            val aboveY = (sidebarRect.top - aboveGapPx - safeBtnH).coerceAtLeast(topSafePx)
            TriggerPlacement(
                x = x,
                y = aboveY,
                width = safeBtnW,
                height = safeBtnH,
                side = side,
                placedAbove = true
            )
        }
    }
}
