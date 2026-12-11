package com.hyperportal.core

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
    val timestamp: Long = System.currentTimeMillis()
)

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
    val enabled: Boolean = true
)

@Serializable
data class RouteMatch(
    val rule: RouteRule,
    val queryText: String,
    val confidence: Float,
    val reason: String
)

@Serializable
data class AiActionCard(
    val intent: String = "open_ai",
    val entity: String = "",
    val summary: String = "",
    val etaText: String? = null,
    val recommendedRuleIds: List<String> = emptyList(),
    val quickActionLabel: String? = null,
    val quickActionUri: String? = null
)
