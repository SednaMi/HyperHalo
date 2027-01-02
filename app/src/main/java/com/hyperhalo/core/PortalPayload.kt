package com.hyperhalo.core

import kotlinx.serialization.Serializable

@Serializable
enum class PayloadType {
    TEXT,
    IMAGE,
    SCREENSHOT,
    GIF,
    LIVE_PHOTO,
    LINK
}

@Serializable
enum class PortalSide {
    LEFT,
    RIGHT
}

@Serializable
data class PortalPayload(
    val type: PayloadType,
    val text: String = "",
    val imagePath: String? = null,
    val sourcePackage: String = "",
    val preferredSide: PortalSide = PortalSide.RIGHT,
    val touchX: Float = -1f,
    val touchY: Float = -1f,
    val contentLeft: Int = -1,
    val contentTop: Int = -1,
    val contentRight: Int = -1,
    val contentBottom: Int = -1,
    val requireCharge: Boolean = false,
    val anchorCharOffset: Int = -1,
    val anchorParagraphRatio: Float = -1f,
    val timestamp: Long = System.currentTimeMillis()
) {
    val hasText: Boolean get() = text.isNotBlank()
    val hasImage: Boolean get() = !imagePath.isNullOrBlank()
    val isMixed: Boolean get() = hasText && hasImage
    val isTextLike: Boolean get() = type == PayloadType.TEXT || type == PayloadType.LINK
    val isMediaType: Boolean get() = type == PayloadType.IMAGE ||
        type == PayloadType.SCREENSHOT ||
        type == PayloadType.GIF ||
        type == PayloadType.LIVE_PHOTO
}

@Serializable
enum class TargetKind {
    APP,
    REGEX,
    PROCESS_TEXT
}

@Serializable
enum class IntentCategory(val displayName: String) {
    NAVIGATION("出行导航"),
    TRAVEL("酒店旅游"),
    MEDIA("影音阅读"),
    SHOPPING("购物比价"),
    FOOD("外卖美食"),
    SEARCH("泛搜索"),
    SOCIAL("社交办公"),
    AI("万能 AI")
}

@Serializable
data class RouteRule(
    val id: String,
    val name: String,
    val packageName: String,
    val category: IntentCategory,
    val schemeTemplate: String,
    val supportsText: Boolean = true,
    val supportsImage: Boolean = false,
    val enabled: Boolean = true,
    val kind: TargetKind = TargetKind.APP,
    val matchRegex: String? = null,
    val extractGroup: Int = 0,
    val openInFreeform: Boolean? = null,
    val hideWhenUnmatched: Boolean = false,
    val activityName: String? = null,
    val description: String = ""
)

@Serializable
data class RouteMatch(
    val rule: RouteRule,
    val queryText: String,
    val confidence: Float,
    val reason: String,
    val extractedGroups: List<String> = emptyList(),
    val manualSelection: Boolean = false
)

@Serializable
data class UrlCleanRule(
    val id: String,
    val name: String,
    val pattern: String,
    val replacement: String = "",
    val enabled: Boolean = true,
    val description: String = ""
)
