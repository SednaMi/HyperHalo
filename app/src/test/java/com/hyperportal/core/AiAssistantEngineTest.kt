package com.hyperportal.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class AiAssistantEngineTest {

    @Test
    fun parseAiActionCard_handlesMarkdownFenceAndExtraProse() {
        val raw = """
            好的，这是解析结果：
            ```json
            {
              "intent": "navigation",
              "entity": "坂田万科",
              "summary": "先去公司坂田万科",
              "etaText": "约25分钟",
              "recommendedRuleIds": ["amap", "baidumap"],
              "quickActionLabel": "高德导航",
              "quickActionUri": "androidamap://poi?keywords=坂田万科"
            }
            ```
            希望有帮助！
        """.trimIndent()

        val card = AiAssistantEngine.parseAiActionCard(raw)
        assertEquals("navigation", card.intent)
        assertEquals("坂田万科", card.entity)
        assertEquals(listOf("amap", "baidumap"), card.recommendedRuleIds)
        assertEquals("高德导航", card.quickActionLabel)
    }

    @Test
    fun offlineHeuristicCard_extractsFirstDestinationForCompanyPattern() {
        val payload = PortalPayload(
            type = PayloadType.TEXT,
            text = "公司在坂田万科，我一会儿先去公司，再去深圳市民中心"
        )
        val card = AiAssistantEngine.offlineHeuristicCard(payload)
        assertEquals("navigation", card.intent)
        assertEquals("坂田万科", card.entity)
        assertTrue(card.quickActionUri?.contains("androidamap://") == true)
    }

    @Test
    fun offlineHeuristicCard_handlesScreenshotWithoutKey() {
        val payload = PortalPayload(
            type = PayloadType.SCREENSHOT,
            imagePath = "/tmp/scr.jpg"
        )
        val card = AiAssistantEngine.offlineHeuristicCard(payload)
        assertEquals("search", card.intent)
        assertTrue(card.recommendedRuleIds.contains("browser"))
    }
}
