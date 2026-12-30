package com.hyperhalo.core

/**
 * Human-readable catalog and description formatter for HyperHalo's smart recognizers,
 * regex-direct routing rules, and URL anti-censorship cleanup rules.
 */
object RegexRuleDescriber {

    data class BuiltInSmartCapability(
        val id: String,
        val group: String,
        val title: String,
        val example: String,
        val description: String
    )

    val builtInCapabilities: List<BuiltInSmartCapability> = listOf(
        BuiltInSmartCapability(
            id = "bilibili_bv",
            group = "影音与内容",
            title = "B 站视频号直达",
            example = "BV1xx411c7mD",
            description = "识别文字里的 B 站 BV 号，自动置顶并直接跳到对应视频播放。"
        ),
        BuiltInSmartCapability(
            id = "shopping_code",
            group = "影音与内容",
            title = "淘口令 / 京东口令",
            example = "￥Ab12Cd34Ef￥ / 3.cn/...",
            description = "识别淘宝或京东商品口令，自动把淘宝/京东排到最前面方便一键打开。"
        ),
        BuiltInSmartCapability(
            id = "express_no",
            group = "生活与出行",
            title = "快递单号查询",
            example = "SF1234567890123",
            description = "识别顺丰、菜鸟、三通一达等单号，优先直达已装快递应用，否则走支付宝/网页查件。"
        ),
        BuiltInSmartCapability(
            id = "phone_number",
            group = "生活与出行",
            title = "电话号码识别",
            example = "+86 138-0013-8000",
            description = "自动提供拨号、存联系人与复制号码快捷入口。"
        ),
        BuiltInSmartCapability(
            id = "calendar_schedule",
            group = "生活与出行",
            title = "日程时间提取",
            example = "明天下午3点半牙科复诊",
            description = "检测到日期与时间表达时，自动置顶「日历」一键新建日程。"
        ),
        BuiltInSmartCapability(
            id = "wechat_miniprogram",
            group = "工具与分享",
            title = "微信小程序直达",
            example = "#小程序://名称/短链",
            description = "识别小程序短链、Scheme 与 wxaurl.cn 链接，自动置顶微信直达打开。"
        ),
        BuiltInSmartCapability(
            id = "cloud_drive",
            group = "工具与分享",
            title = "网盘链接与提取码",
            example = "pan.baidu.com/s/... 提取码 ab12",
            description = "自动匹配百度/夸克/阿里/123 等网盘，并尽量自动拼接或带入提取码。"
        ),
        BuiltInSmartCapability(
            id = "url_anti_censor",
            group = "工具与分享",
            title = "防和谐网址自动清洗",
            example = "pan.baidu删.com/s/1去abc",
            description = "自动去除网址里夹杂的「删」「去」等干扰字、表情和全角标点，还原成可打开链接。"
        )
    )

    val capabilityGroups: List<Pair<String, List<BuiltInSmartCapability>>> =
        builtInCapabilities.groupBy { it.group }.toList()

    fun describeRouteRule(rule: RouteRule): String {
        val explicit = rule.description.trim()
        if (explicit.isNotEmpty()) return explicit

        return when (rule.id) {
            "regex_bilibili_bv" -> "自动识别文字里的 B 站 BV 视频号，直接跳到 B 站播放。"
            else -> {
                val targetName = rule.name.ifBlank { rule.packageName.ifBlank { "目标应用" } }
                if (!rule.matchRegex.isNullOrBlank()) {
                    val visibility = if (rule.hideWhenUnmatched) "平时自动隐藏，命中时置顶出现" else "命中时自动置顶"
                    "识别特定格式文本后直接打开「$targetName」（$visibility）。"
                } else {
                    "将选中内容直接发送到「$targetName」。"
                }
            }
        }
    }

    fun describeUrlCleanRule(rule: UrlCleanRule): String {
        val explicit = rule.description.trim()
        if (explicit.isNotEmpty()) return explicit
        val replacementLabel = if (rule.replacement.isEmpty()) "空（直接删除）" else "「${rule.replacement}」"
        return "在识别网址前，把命中内容替换为 $replacementLabel。"
    }
}
