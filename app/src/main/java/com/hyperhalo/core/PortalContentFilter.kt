package com.hyperhalo.core

/**
 * Shared filtering rules for player noise labels, video edge speed-up zones, and default blacklist.
 */
object PortalContentFilter {

    val DEFAULT_BLACKLIST: Set<String> = setOf(
        "com.tencent.tmgp.sgame",
        "com.miHoYo.Yuanshen",
        "bin.mt.plus",
        "bin.mt.plus.canary"
    )

    val VIDEO_SPEED_APPS: Set<String> = setOf(
        "com.ss.android.ugc.aweme",
        "com.ss.android.ugc.aweme.lite",
        "tv.danmaku.bili",
        "com.qiyi.video",
        "com.youku.phone",
        "com.tencent.qqlive",
        "com.smile.gifmaker"
    )

    private val PLAYER_NOISE_REGEX = Regex(
        """^(暂停|播放|静音|取消静音|点赞|收藏|转发|分享|评论|清屏|倍速|全屏|退出全屏)(视频|音乐|音频)?[，,。.\s]*(按钮)?$"""
    )

    private val EXACT_NOISE_TEXTS = setOf(
        "暂停视频，按钮",
        "暂停视频",
        "播放视频，按钮",
        "播放视频",
        "双击点赞",
        "倍速播放",
        "清屏"
    )

    private val VOICE_BUTTON_ZH_EXACT = setOf(
        "按住说话",
        "松开发送",
        "松开结束",
        "松开取消",
        "上滑取消",
        "滑到这里取消",
        "松开转文字",
        "转文字",
        "取消发送"
    )

    private val VOICE_BUTTON_EN_EXACT = setOf(
        "hold to talk",
        "release to send",
        "release to cancel",
        "slide up to cancel"
    )

    private val NAV_ACTION_TOKENS = listOf(
        "返回",
        "关闭",
        "搜索",
        "更多",
        "分享",
        "点赞",
        "赞",
        "收藏",
        "评论",
        "菜单",
        "设置",
        "主页",
        "首页",
        "back",
        "close",
        "navigate up",
        "search",
        "more",
        "share",
        "menu",
        "settings"
    )

    private val WHITESPACE_REGEX = Regex("""\s+""")

    fun isNavigationActionDescription(desc: String?): Boolean {
        val clean = desc?.trim().orEmpty()
        if (clean.isEmpty() || clean.length > 16) return false
        val normalized = clean.replace(WHITESPACE_REGEX, " ").lowercase()
        val strippedZh = normalized
            .removeSuffix("，按钮")
            .removeSuffix(",按钮")
            .removeSuffix("按钮")
            .trim()
        return NAV_ACTION_TOKENS.any { token ->
            strippedZh == token || strippedZh.startsWith("$token ") || strippedZh.startsWith("$token，") || strippedZh.startsWith("$token,")
        }
    }

    fun isInTopOrBottomChromeBar(
        topPx: Int,
        bottomPx: Int,
        screenHeightPx: Int,
        density: Float
    ): Boolean {
        if (screenHeightPx <= 0 || density <= 0f) return false
        val topLimitPx = 108f * density
        val bottomLimitPx = screenHeightPx - (76f * density)
        return bottomPx <= topLimitPx || topPx >= bottomLimitPx
    }

    fun isVoiceHoldButtonText(rawText: String): Boolean {
        val text = rawText.trim()
        if (text.isBlank()) return false
        val zhNormalized = text
            .replace(WHITESPACE_REGEX, "")
            .removeSuffix("，按钮")
            .removeSuffix(",按钮")
            .removeSuffix("按钮")
        if (zhNormalized in VOICE_BUTTON_ZH_EXACT) return true
        val enNormalized = text.replace(WHITESPACE_REGEX, " ").lowercase()
        return enNormalized in VOICE_BUTTON_EN_EXACT
    }

    fun isNoisePlayerText(rawText: String): Boolean {
        val text = rawText.trim()
        if (text.isBlank()) return true
        if (isVoiceHoldButtonText(text)) return true
        if (text in EXACT_NOISE_TEXTS) return true
        if (PLAYER_NOISE_REGEX.matches(text)) return true
        if (text.length <= 12 && (text.endsWith("，按钮") || text.endsWith(",按钮"))) {
            return true
        }
        return false
    }

    private val DOUYIN_PACKAGES: Set<String> = setOf(
        "com.ss.android.ugc.aweme",
        "com.ss.android.ugc.aweme.lite"
    )

    fun isVideoEdgeSpeedZone(sourcePkg: String, touchX: Float, screenWidth: Int): Boolean {
        if (sourcePkg !in VIDEO_SPEED_APPS) return false
        if (screenWidth <= 0 || touchX < 0f) return false
        return touchX < screenWidth * 0.22f || touchX > screenWidth * 0.78f
    }

    /**
     * Strict Douyin 2x speed-up edge guard for near-fullscreen playback surfaces regardless of
     * whether the topmost hit view is a TextureView/SurfaceView or an overlying cover ImageView.
     */
    fun isDouyinFullscreenEdgeSpeedZone(
        sourcePkg: String,
        touchX: Float,
        screenWidth: Int,
        viewWidth: Int,
        viewHeight: Int,
        screenHeight: Int
    ): Boolean {
        if (sourcePkg !in DOUYIN_PACKAGES) return false
        if (!isVideoEdgeSpeedZone(sourcePkg, touchX, screenWidth)) return false
        if (viewWidth <= 0 || viewHeight <= 0 || screenHeight <= 0) return false
        return viewWidth >= screenWidth * 0.85f && viewHeight >= screenHeight * 0.65f
    }

    /**
     * View-aware edge speed-up zone filter: prevents Douyin's 2x video edge-speed guard from
     * blocking long-press capture on comments, multi-slide 图文 photo carousels, grids, and
     * non-fullscreen ImageViews.
     */
    fun isVideoEdgeSpeedZone(
        sourcePkg: String,
        touchX: Float,
        screenWidth: Int,
        viewWidth: Int,
        viewHeight: Int,
        screenHeight: Int,
        isVideoOrFeedSurface: Boolean
    ): Boolean {
        if (!isVideoEdgeSpeedZone(sourcePkg, touchX, screenWidth)) return false
        if (sourcePkg in DOUYIN_PACKAGES) {
            // Only guard actual near-fullscreen video playback surfaces in Douyin.
            if (!isVideoOrFeedSurface) return false
            if (viewWidth > 0 && viewHeight > 0 && screenHeight > 0) {
                val isNearFullscreen = viewWidth >= screenWidth * 0.85f && viewHeight >= screenHeight * 0.65f
                if (!isNearFullscreen) return false
            }
            return true
        }
        // For other video apps, allow small/non-fullscreen image thumbnails & comment cards.
        if (!isVideoOrFeedSurface && viewWidth > 0 && viewHeight > 0 && screenHeight > 0) {
            if (viewWidth < screenWidth * 0.75f || viewHeight < screenHeight * 0.35f) {
                return false
            }
        }
        return true
    }

    /**
     * Bounds-aware edge speed-up guard for MIUI ContentExtension (Taplus) triggers.
     * Allows small chat stickers / messages / comment cards sitting near the left/right edges
     * while preserving fullscreen 2x speed-up protection on video playback surfaces.
     */
    fun shouldBlockTaplusEdgeSpeedZone(
        sourcePkg: String,
        touchX: Float,
        screenWidth: Int,
        contentWidth: Int,
        contentHeight: Int,
        screenHeight: Int,
        bitmapWidth: Int = 0,
        bitmapHeight: Int = 0
    ): Boolean {
        if (!isVideoEdgeSpeedZone(sourcePkg, touchX, screenWidth)) return false
        val effW = if (contentWidth > 0 && contentHeight > 0) contentWidth else bitmapWidth
        val effH = if (contentWidth > 0 && contentHeight > 0) contentHeight else bitmapHeight
        if (sourcePkg in DOUYIN_PACKAGES) {
            return if (effW > 0 && effH > 0 && screenHeight > 0) {
                isDouyinFullscreenEdgeSpeedZone(sourcePkg, touchX, screenWidth, effW, effH, screenHeight)
            } else {
                true
            }
        }
        if (effW > 0 && effH > 0 && screenHeight > 0 &&
            (effW < screenWidth * 0.75f || effH < screenHeight * 0.35f)
        ) {
            return false
        }
        return true
    }
}
