package com.hyperportal.core

import android.net.Uri

/**
 * Two-stage intent router:
 * - Stage 1 (< 30ms local deterministic matching) so the side portal opens with zero lag.
 * - Stage 2 (async LLM refinement) merges refined entity & recommended rule IDs.
 */
object IntentRouter {

    private val taobaoCodeRegex = Regex("""[￥₤₴€$][\w]{8,14}[￥₤₴€$]|tb\.cn|m\.tb\.cn""")
    private val jdCodeRegex = Regex("""3\.cn|jd\.com|京东口令""")
    private val urlRegex = Regex("""https?://\S+""")
    private val addressHintRegex = Regex("""(省|市|区|县|街道|路|大道|广场|中心|大厦|酒店|站|机场|地铁|万科|车公庙|口附近|导航|怎么去|多久)""")
    private val hotelHintRegex = Regex("""(酒店|民宿|宾馆|住宿|订房|攻略|附近住)""")
    private val foodHintRegex = Regex("""(吃什么|去哪吃|外卖|麦当劳|肯德基|奶茶|火锅|烧烤|点餐|套餐|鸡丁|探鱼)""")
    private val mediaHintRegex = Regex("""(电视剧|电影|动漫|番剧|小说|听歌|音乐|更新了|好看|修仙|庆余年|渡口)""")
    private val shoppingHintRegex = Regex("""(同款|买一个|推荐一款|猫砂盆|显卡|耳机|手机|电脑|性价比|优惠|淘宝|京东)""")

    val builtInRules: List<RouteRule> = listOf(
        // Always-available AI omnibox
        RouteRule(
            id = "ai_assistant",
            name = "万能 AI 助手",
            packageName = "com.hyperportal",
            category = IntentCategory.AI,
            schemeTemplate = "hyperportal://ai?q={q}",
            supportsText = true,
            supportsImage = true
        ),
        // 出行导航
        RouteRule(
            id = "amap",
            name = "高德地图",
            packageName = "com.autonavi.minimap",
            category = IntentCategory.NAVIGATION,
            schemeTemplate = "androidamap://poi?sourceApplication=HyperPortal&keywords={q}"
        ),
        RouteRule(
            id = "baidumap",
            name = "百度地图",
            packageName = "com.baidu.BaiduMap",
            category = IntentCategory.NAVIGATION,
            schemeTemplate = "baidumap://map/place/search?query={q}&src=HyperPortal"
        ),
        // 酒店旅游
        RouteRule(
            id = "ctrip",
            name = "携程旅行",
            packageName = "ctrip.android.view",
            category = IntentCategory.TRAVEL,
            schemeTemplate = "ctrip://wireless/hotel_list?keyword={q}"
        ),
        RouteRule(
            id = "fliggy",
            name = "飞猪旅行",
            packageName = "com.taobao.trip",
            category = IntentCategory.TRAVEL,
            schemeTemplate = "fliggy://search?keyword={q}"
        ),
        // 购物比价
        RouteRule(
            id = "taobao",
            name = "淘宝",
            packageName = "com.taobao.taobao",
            category = IntentCategory.SHOPPING,
            schemeTemplate = "taobao://s.taobao.com/search?q={q}",
            supportsImage = true
        ),
        RouteRule(
            id = "jd",
            name = "京东",
            packageName = "com.jingdong.app.mall",
            category = IntentCategory.SHOPPING,
            schemeTemplate = "openapp.jdmobile://virtual?params=%7B%22category%22%3A%22jump%22%2C%22des%22%3A%22productList%22%2C%22keyWord%22%3A%22{q}%22%7D",
            supportsImage = true
        ),
        RouteRule(
            id = "pdd",
            name = "拼多多",
            packageName = "com.xunmeng.pinduoduo",
            category = IntentCategory.SHOPPING,
            schemeTemplate = "pinduoduo://com.xunmeng.pinduoduo/search_result.html?search_key={q}",
            supportsImage = true
        ),
        // 外卖美食
        RouteRule(
            id = "meituan",
            name = "美团外卖",
            packageName = "com.sankuai.meituan",
            category = IntentCategory.FOOD,
            schemeTemplate = "imeituan://www.meituan.com/search?q={q}"
        ),
        RouteRule(
            id = "eleme",
            name = "饿了么",
            packageName = "me.ele",
            category = IntentCategory.FOOD,
            schemeTemplate = "eleme://search?keyword={q}"
        ),
        // 影音阅读
        RouteRule(
            id = "bilibili",
            name = "哔哩哔哩",
            packageName = "tv.danmaku.bili",
            category = IntentCategory.MEDIA,
            schemeTemplate = "bilibili://search?keyword={q}"
        ),
        RouteRule(
            id = "iqiyi",
            name = "爱奇艺",
            packageName = "com.qiyi.video",
            category = IntentCategory.MEDIA,
            schemeTemplate = "iqiyi://mobile/search?key={q}"
        ),
        RouteRule(
            id = "youku",
            name = "优酷",
            packageName = "com.youku.phone",
            category = IntentCategory.MEDIA,
            schemeTemplate = "youku://search?keyword={q}"
        ),
        RouteRule(
            id = "qqmusic",
            name = "QQ 音乐",
            packageName = "com.tencent.qqmusic",
            category = IntentCategory.MEDIA,
            schemeTemplate = "qqmusic://qq.com/ui/search?k={q}"
        ),
        RouteRule(
            id = "dragonread",
            name = "番茄小说",
            packageName = "com.dragon.read",
            category = IntentCategory.MEDIA,
            schemeTemplate = "dragonread://search?keyword={q}"
        ),
        // 泛搜索
        RouteRule(
            id = "browser",
            name = "浏览器搜索",
            packageName = "com.android.browser",
            category = IntentCategory.SEARCH,
            schemeTemplate = "https://www.bing.com/search?q={q}",
            supportsImage = true
        ),
        RouteRule(
            id = "xhs",
            name = "小红书",
            packageName = "com.xingin.xhs",
            category = IntentCategory.SEARCH,
            schemeTemplate = "xhsdiscover://search/result?keyword={q}",
            supportsImage = true
        ),
        RouteRule(
            id = "zhihu",
            name = "知乎",
            packageName = "com.zhihu.android",
            category = IntentCategory.SEARCH,
            schemeTemplate = "zhihu://search?q={q}"
        ),
        // 社交办公
        RouteRule(
            id = "wechat",
            name = "微信分享",
            packageName = "com.tencent.mm",
            category = IntentCategory.SOCIAL,
            schemeTemplate = "action://share",
            supportsImage = true
        )
    )

    fun allRules(): List<RouteRule> {
        val disabled = PortalPrefs.settings.value.disabledRuleIds
        return (builtInRules + PortalPrefs.getCustomRules()).map {
            it.copy(enabled = it.id !in disabled)
        }
    }

    /** Stage 1: Instant local routing (< 30ms) */
    fun matchLocal(payload: PortalPayload): List<RouteMatch> {
        val activeRules = allRules().filter { it.enabled }
        val text = payload.text.trim()
        val isImage = payload.type in setOf(
            PayloadType.IMAGE,
            PayloadType.SCREENSHOT,
            PayloadType.GIF,
            PayloadType.LIVE_PHOTO
        )

        val scored = mutableListOf<RouteMatch>()

        for (rule in activeRules) {
            if (isImage && !rule.supportsImage) continue
            if (!isImage && !rule.supportsText) continue

            var score = 0.25f
            var reason = "通用快捷直达"

            when {
                rule.id == "ai_assistant" -> {
                    score = if (isImage) 0.98f else 0.85f
                    reason = if (isImage) "整图多模态解析" else "一站式 AI 理解"
                }

                isImage && rule.id == "wechat" -> {
                    score = 0.92f
                    reason = "直发原图 / 表情包"
                }

                isImage && rule.category == IntentCategory.SHOPPING -> {
                    score = 0.88f
                    reason = "按图搜同款"
                }

                isImage && rule.id == "browser" -> {
                    score = 0.82f
                    reason = "浏览器识图"
                }

                taobaoCodeRegex.containsMatchIn(text) && rule.id == "taobao" -> {
                    score = 0.99f
                    reason = "识别到淘口令"
                }

                jdCodeRegex.containsMatchIn(text) && rule.id == "jd" -> {
                    score = 0.99f
                    reason = "识别到京东口令"
                }

                urlRegex.containsMatchIn(text) && rule.id == "browser" -> {
                    score = 0.95f
                    reason = "直接打开链接"
                }

                hotelHintRegex.containsMatchIn(text) && rule.category == IntentCategory.TRAVEL -> {
                    score = 0.93f
                    reason = "酒店 / 旅游攻略"
                }

                addressHintRegex.containsMatchIn(text) && rule.category == IntentCategory.NAVIGATION -> {
                    score = 0.94f
                    reason = "地址直达导航"
                }

                foodHintRegex.containsMatchIn(text) && rule.category == IntentCategory.FOOD -> {
                    score = 0.91f
                    reason = "外卖 / 美食点餐"
                }

                mediaHintRegex.containsMatchIn(text) && rule.category == IntentCategory.MEDIA -> {
                    score = 0.90f
                    reason = "影音 / 小说直达"
                }

                shoppingHintRegex.containsMatchIn(text) && rule.category == IntentCategory.SHOPPING -> {
                    score = 0.89f
                    reason = "商品语义搜索"
                }
            }

            scored += RouteMatch(
                rule = rule,
                queryText = text,
                confidence = score,
                reason = reason
            )
        }

        return scored
            .sortedByDescending { it.confidence }
            .take(8)
    }

    /** Stage 2: Merge async AI semantic refinement into existing ranked matches. */
    fun mergeAiResult(
        localMatches: List<RouteMatch>,
        aiCard: AiActionCard
    ): List<RouteMatch> {
        val activeRulesById = allRules().filter { it.enabled }.associateBy { it.id }
        val refinedEntity = aiCard.entity.ifBlank { localMatches.firstOrNull()?.queryText.orEmpty() }
        val result = mutableListOf<RouteMatch>()
        val seen = mutableSetOf<String>()

        // Always keep AI card entry near top
        activeRulesById["ai_assistant"]?.let { aiRule ->
            result += RouteMatch(
                rule = aiRule,
                queryText = refinedEntity,
                confidence = 1.0f,
                reason = aiCard.etaText ?: aiCard.summary.take(18).ifBlank { "AI 行动卡片" }
            )
            seen += aiRule.id
        }

        // Promote AI-recommended targets with purified entity
        aiCard.recommendedRuleIds.forEachIndexed { idx, id ->
            val rule = activeRulesById[id] ?: return@forEachIndexed
            if (seen.add(id)) {
                result += RouteMatch(
                    rule = rule,
                    queryText = refinedEntity,
                    confidence = 0.97f - idx * 0.02f,
                    reason = "AI 提纯：${refinedEntity.take(12)}"
                )
            }
        }

        // Append remaining local matches
        for (match in localMatches) {
            if (seen.add(match.rule.id)) {
                result += match.copy(queryText = refinedEntity)
            }
        }
        return result.take(8)
    }

    fun buildTargetUri(rule: RouteRule, query: String): String {
        val trimmed = query.trim()
        if (rule.id == "browser" && urlRegex.containsMatchIn(trimmed)) {
            return urlRegex.find(trimmed)!!.value
        }
        return rule.schemeTemplate.replace("{q}", Uri.encode(trimmed))
    }
}
