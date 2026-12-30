package com.hyperhalo.core

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class RegexRuleDescriberTest {

    @Test
    fun builtInCapabilities_areNonEmptyAndGrouped() {
        assertTrue(RegexRuleDescriber.builtInCapabilities.size >= 8)
        assertTrue(RegexRuleDescriber.capabilityGroups.size >= 3)
        for ((group, items) in RegexRuleDescriber.capabilityGroups) {
            assertTrue(group.isNotBlank())
            assertTrue(items.isNotEmpty())
            items.forEach {
                assertTrue(it.title.isNotBlank())
                assertTrue(it.example.isNotBlank())
                assertTrue(it.description.isNotBlank())
            }
        }
    }

    @Test
    fun describeRouteRule_prefersExplicitDescriptionAndHidesRawRegex() {
        val bvRule = IntentRouter.builtInRules.first { it.id == "regex_bilibili_bv" }
        val bvDesc = RegexRuleDescriber.describeRouteRule(bvRule)
        assertTrue(bvDesc.contains("BV"))
        assertFalse(bvDesc.contains("""\b"""))

        val custom = RouteRule(
            id = "regex_order",
            name = "订单助手",
            packageName = "com.example.order",
            category = IntentCategory.SHOPPING,
            schemeTemplate = "order://{1}",
            kind = TargetKind.REGEX,
            matchRegex = """ORD-(\d{8,12})""",
            hideWhenUnmatched = true
        )
        val desc = RegexRuleDescriber.describeRouteRule(custom)
        assertTrue(desc.contains("订单助手"))
        assertFalse(desc.contains("""\d"""))
    }

    @Test
    fun describeUrlCleanRule_handlesExplicitAndFallbackDescriptions() {
        val explicit = UrlCleanRule(
            id = "c1",
            name = "去跟踪参数",
            pattern = """[?&]utm_[^&]+""",
            replacement = "",
            description = "删除链接末尾的统计跟踪参数"
        )
        assertTrue(RegexRuleDescriber.describeUrlCleanRule(explicit).contains("统计跟踪参数"))

        val implicit = UrlCleanRule(
            id = "c2",
            name = "去除干扰字",
            pattern = "删掉",
            replacement = ""
        )
        assertTrue(RegexRuleDescriber.describeUrlCleanRule(implicit).contains("直接删除"))
    }
}
