package com.hyperportal.core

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

    fun isNoisePlayerText(rawText: String): Boolean {
        val text = rawText.trim()
        if (text.isBlank()) return true
        if (text in EXACT_NOISE_TEXTS) return true
        if (PLAYER_NOISE_REGEX.matches(text)) return true
        if (text.length <= 12 && (text.endsWith("，按钮") || text.endsWith(",按钮"))) {
            return true
        }
        return false
    }

    fun isVideoEdgeSpeedZone(sourcePkg: String, touchX: Float, screenWidth: Int): Boolean {
        if (sourcePkg !in VIDEO_SPEED_APPS) return false
        if (screenWidth <= 0 || touchX < 0f) return false
        return touchX < screenWidth * 0.22f || touchX > screenWidth * 0.78f
    }
}
