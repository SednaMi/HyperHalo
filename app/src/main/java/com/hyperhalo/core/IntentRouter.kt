package com.hyperhalo.core

import java.net.URLEncoder

/**
 * Fast local intent router with installed-app filtering and Gemini / DeepSeek first-class support.
 */
object IntentRouter {

    private val taobaoCodeRegex = Regex("""[￥₤₴€$][\w]{8,14}[￥₤₴€$]|tb\.cn|m\.tb\.cn""")
    private val jdCodeRegex = Regex("""3\.cn|jd\.com|京东口令""")
    private val addressHintRegex = Regex("""(省|市|区|县|街道|路|大道|广场|中心|大厦|酒店|站|机场|地铁|万科|车公庙|万象城|城|湾|商场|购物|公园|医院|学校|大学|小区|花园|馆|院|店|碰面|见面|口附近|导航|怎么去|多久|位置|地址|高德|百度)""")
    private val hotelHintRegex = Regex("""(酒店|民宿|宾馆|住宿|订房|攻略|附近住)""")
    private val foodHintRegex = Regex("""(吃什么|去哪吃|外卖|麦当劳|肯德基|奶茶|火锅|烧烤|点餐|套餐|鸡丁|探鱼)""")
    private val mediaHintRegex = Regex("""(电视剧|电影|动漫|番剧|小说|听歌|音乐|更新了|好看|修仙|庆余年|渡口|视频|歌|单曲|专辑|歌手|网易云|游戏|攻略|b站|up主|插画)""")
    private val shoppingHintRegex = Regex("""(同款|买一个|推荐一款|猫砂盆|显卡|耳机|手机|电脑|性价比|优惠|淘宝|京东|闲鱼)""")

    val alwaysAvailableIds: Set<String> = setOf("bigbang", "copy", "browser", "gallery")
    val pinnedTextActionIds: Set<String> = setOf("bigbang", "copy")
    private val urlAwareBrowserIds = setOf("browser", "chrome", "quark", "edge")
    private val browserPackages = setOf(
        "com.android.browser",
        "com.mi.globalbrowser",
        "com.android.chrome",
        "com.quark.browser",
        "com.microsoft.emmx",
        "org.mozilla.firefox",
        "com.UCMobile",
        "com.tencent.mtt",
        "mark.via",
        "com.kiwibrowser.browser",
        "com.brave.browser"
    )

    private val DEFAULT_RULE_ORDER: List<String> = listOf(
        "gallery", "gemini", "wechat", "browser", "deepseek",
        "taobao", "jd", "amap", "xhs", "bilibili", "piliplus", "douyin",
        "netease", "qq", "notes", "quark", "chrome", "edge", "coolapk", "zhihu", "weibo"
    )

    val builtInRules: List<RouteRule> = listOf(
        RouteRule(
            id = "bigbang",
            name = "文字大爆炸",
            packageName = "",
            category = IntentCategory.SEARCH,
            schemeTemplate = "action://big_bang",
            supportsText = true,
            supportsImage = false
        ),
        RouteRule(
            id = "copy",
            name = "复制",
            packageName = "",
            category = IntentCategory.SOCIAL,
            schemeTemplate = "action://copy_text",
            supportsText = true,
            supportsImage = false
        ),
        RouteRule(
            id = "gallery",
            name = "相册",
            packageName = "com.miui.gallery",
            category = IntentCategory.SOCIAL,
            schemeTemplate = "action://save_gallery",
            supportsText = false,
            supportsImage = true
        ),
        // AI 桌面入口（零 API 成本直接发送 / 复制粘贴）
        RouteRule(
            id = "gemini",
            name = "Gemini",
            packageName = "com.google.android.apps.bard",
            category = IntentCategory.AI,
            schemeTemplate = "action://share",
            supportsText = true,
            supportsImage = true
        ),
        RouteRule(
            id = "deepseek",
            name = "DeepSeek",
            packageName = "com.deepseek.chat",
            category = IntentCategory.AI,
            schemeTemplate = "action://process_text",
            supportsText = true,
            supportsImage = true
        ),
        RouteRule(
            id = "doubao",
            name = "豆包",
            packageName = "com.larus.nova",
            category = IntentCategory.AI,
            schemeTemplate = "action://share",
            supportsText = true,
            supportsImage = true
        ),
        RouteRule(
            id = "rikkahub",
            name = "RikkaHub",
            packageName = "me.rerere.rikkahub",
            category = IntentCategory.AI,
            schemeTemplate = "action://process_text",
            supportsText = true,
            supportsImage = false
        ),
        // 出行导航
        RouteRule(
            id = "amap",
            name = "高德地图",
            packageName = "com.autonavi.minimap",
            category = IntentCategory.NAVIGATION,
            schemeTemplate = "androidamap://poi?sourceApplication=HyperHalo&keywords={q}"
        ),
        RouteRule(
            id = "baidumap",
            name = "百度地图",
            packageName = "com.baidu.BaiduMap",
            category = IntentCategory.NAVIGATION,
            schemeTemplate = "baidumap://map/place/search?query={q}&src=HyperHalo"
        ),
        // 购物比价
        RouteRule(
            id = "taobao",
            name = "淘宝",
            packageName = "com.taobao.taobao",
            category = IntentCategory.SHOPPING,
            schemeTemplate = "https://s.m.taobao.com/h5?q={q}",
            supportsImage = true
        ),
        RouteRule(
            id = "idlefish",
            name = "闲鱼",
            packageName = "com.taobao.idlefish",
            category = IntentCategory.SHOPPING,
            schemeTemplate = "fleamarket://search?keyword={q}",
            supportsImage = true
        ),
        RouteRule(
            id = "jd",
            name = "京东",
            packageName = "com.jingdong.app.mall",
            category = IntentCategory.SHOPPING,
            schemeTemplate = "action://jd_search",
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
            name = "美团",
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
        RouteRule(
            id = "dianping",
            name = "大众点评",
            packageName = "com.dianping.v1",
            category = IntentCategory.FOOD,
            schemeTemplate = "dianping://searchshoplist?keyword={q}"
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
        // 影音阅读
        RouteRule(
            id = "douyin",
            name = "抖音",
            packageName = "com.ss.android.ugc.aweme",
            category = IntentCategory.MEDIA,
            schemeTemplate = "snssdk1128://search/result?keyword={q}"
        ),
        RouteRule(
            id = "bilibili",
            name = "哔哩哔哩",
            packageName = "tv.danmaku.bili",
            category = IntentCategory.MEDIA,
            schemeTemplate = "bilibili://search?keyword={q}"
        ),
        RouteRule(
            id = "dragonread",
            name = "番茄小说",
            packageName = "com.dragon.read",
            category = IntentCategory.MEDIA,
            schemeTemplate = "dragonread://search?keyword={q}"
        ),
        RouteRule(
            id = "qqmusic",
            name = "QQ 音乐",
            packageName = "com.tencent.qqmusic",
            category = IntentCategory.MEDIA,
            schemeTemplate = "qqmusic://qq.com/ui/search?k={q}"
        ),
        RouteRule(
            id = "netease",
            name = "网易云音乐",
            packageName = "com.netease.cloudmusic",
            category = IntentCategory.MEDIA,
            schemeTemplate = "orpheus://nm/search/result?keyword={q}"
        ),
        RouteRule(
            id = "piliplus",
            name = "PiliPlus",
            packageName = "com.aritxonly.hyperpiliplus.btr",
            category = IntentCategory.MEDIA,
            schemeTemplate = "https://search.bilibili.com/all?keyword={q}"
        ),
        RouteRule(
            id = "taptap",
            name = "TapTap",
            packageName = "com.taptap",
            category = IntentCategory.MEDIA,
            schemeTemplate = "taptap://taptap.cn/search?kw={q}"
        ),
        RouteRule(
            id = "pixiv",
            name = "Pixiv",
            packageName = "ceui.lisa.pixiv",
            category = IntentCategory.MEDIA,
            schemeTemplate = "https://www.pixiv.net/tags/{q}"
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
        // 搜索社区
        RouteRule(
            id = "xhs",
            name = "小红书",
            packageName = "com.xingin.xhs",
            category = IntentCategory.SEARCH,
            schemeTemplate = "xhsdiscover://search/result?keyword={q}",
            supportsImage = true
        ),
        RouteRule(
            id = "quark",
            name = "夸克",
            packageName = "com.quark.browser",
            category = IntentCategory.SEARCH,
            schemeTemplate = "https://quark.sm.cn/s?q={q}",
            supportsImage = true
        ),
        RouteRule(
            id = "chrome",
            name = "Chrome",
            packageName = "com.android.chrome",
            category = IntentCategory.SEARCH,
            schemeTemplate = "https://www.google.com/search?q={q}",
            supportsImage = true
        ),
        RouteRule(
            id = "zhihu",
            name = "知乎",
            packageName = "com.zhihu.android",
            category = IntentCategory.SEARCH,
            schemeTemplate = "zhihu://search?q={q}"
        ),
        RouteRule(
            id = "weibo",
            name = "微博",
            packageName = "com.sina.weibo",
            category = IntentCategory.SEARCH,
            schemeTemplate = "sinaweibo://searchall?q={q}",
            supportsImage = true
        ),
        RouteRule(
            id = "coolapk",
            name = "酷安",
            packageName = "com.coolapk.market",
            category = IntentCategory.SEARCH,
            schemeTemplate = "coolmarket://com.coolapk.market/search?q={q}",
            supportsImage = true
        ),
        RouteRule(
            id = "edge",
            name = "Edge",
            packageName = "com.microsoft.emmx",
            category = IntentCategory.SEARCH,
            schemeTemplate = "https://www.bing.com/search?q={q}",
            supportsImage = true
        ),
        RouteRule(
            id = "github",
            name = "GitHub",
            packageName = "com.github.android",
            category = IntentCategory.SEARCH,
            schemeTemplate = "https://github.com/search?q={q}"
        ),
        RouteRule(
            id = "alipay",
            name = "支付宝",
            packageName = "com.eg.android.AlipayGphone",
            category = IntentCategory.SEARCH,
            schemeTemplate = "alipays://platformapi/startapp?appId=20001003&keyword={q}"
        ),
        RouteRule(
            id = "browser",
            name = "浏览器",
            packageName = "",
            category = IntentCategory.SEARCH,
            schemeTemplate = "https://www.bing.com/search?q={q}",
            supportsImage = true
        ),
        // 社交分享
        RouteRule(
            id = "wechat",
            name = "微信",
            packageName = "com.tencent.mm",
            category = IntentCategory.SOCIAL,
            schemeTemplate = "action://share",
            supportsImage = true
        ),
        RouteRule(
            id = "qq",
            name = "QQ",
            packageName = "com.tencent.mobileqq",
            category = IntentCategory.SOCIAL,
            schemeTemplate = "action://share",
            supportsText = true,
            supportsImage = true
        ),
        RouteRule(
            id = "notes",
            name = "小米笔记",
            packageName = "com.miui.notes",
            category = IntentCategory.SOCIAL,
            schemeTemplate = "action://share",
            supportsText = true,
            supportsImage = true
        ),
        RouteRule(
            id = "x",
            name = "X",
            packageName = "com.twitter.android",
            category = IntentCategory.SOCIAL,
            schemeTemplate = "https://x.com/search?q={q}",
            supportsImage = true
        ),
        RouteRule(
            id = "baidunetdisk",
            name = "百度网盘",
            packageName = "com.baidu.netdisk",
            category = IntentCategory.SOCIAL,
            schemeTemplate = "action://share",
            supportsImage = true
        ),
        RouteRule(
            id = "telegram",
            name = "Telegram",
            packageName = "org.telegram.messenger",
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

    fun orderedRules(customOrder: List<String> = PortalPrefs.settings.value.ruleOrderIds): List<RouteRule> {
        val rules = allRules()
        val byId = rules.associateBy { it.id }
        val ordered = ArrayList<RouteRule>(rules.size)
        val seen = HashSet<String>(rules.size)

        val priorityIds = if (customOrder.isNotEmpty()) {
            customOrder + DEFAULT_RULE_ORDER
        } else {
            DEFAULT_RULE_ORDER
        }

        for (id in priorityIds) {
            val rule = byId[id] ?: continue
            if (seen.add(id)) {
                ordered += rule
            }
        }
        for (rule in rules) {
            if (seen.add(rule.id)) {
                ordered += rule
            }
        }
        return ordered
    }

    private data class RankedCandidate(
        val rule: RouteRule,
        val pinPriority: Int,
        val baseIndex: Int,
        val reason: String
    )

    /**
     * Fixed bottom utility slots for text payloads ("bigbang", "copy") shown in the
     * lower section of the single-capsule dock, separated from user apps.
     */
    fun pinnedTextMatches(payload: PortalPayload): List<RouteMatch> {
        if (payload.type != PayloadType.TEXT) return emptyList()
        val text = payload.text.trim()
        val byId = allRules().filter { it.enabled }.associateBy { it.id }
        return listOf("bigbang", "copy").mapNotNull { id ->
            val rule = byId[id] ?: return@mapNotNull null
            RouteMatch(
                rule = rule,
                queryText = text,
                confidence = 1.0f,
                reason = defaultReasonFor(rule, isImage = false)
            )
        }
    }

    /**
     * Stage 1: Instant local routing (< 30ms).
     * Follows custom or default rule order, with temporary smart-intent pinning for high-signal
     * text payloads (shopping codes, URLs, addresses, hotels, food, shopping, media).
     */
    fun matchLocal(
        payload: PortalPayload,
        installedPackages: Set<String>? = null,
        onlyInstalled: Boolean = false,
        customOrderOverride: List<String>? = null
    ): List<RouteMatch> {
        val effectiveOrder = customOrderOverride ?: PortalPrefs.settings.value.ruleOrderIds
        val activeRules = orderedRules(effectiveOrder).filter { it.enabled }
        val text = payload.text.trim()
        val isImage = payload.type in setOf(
            PayloadType.IMAGE,
            PayloadType.SCREENSHOT,
            PayloadType.GIF,
            PayloadType.LIVE_PHOTO
        )

        val hasTaobaoCode = !isImage && taobaoCodeRegex.containsMatchIn(text)
        val hasJdCode = !isImage && jdCodeRegex.containsMatchIn(text)
        val hasUrl = !isImage && UrlExtractor.extractFirstUrl(text) != null
        val browserEnabled = activeRules.any { it.id == "browser" && it.supportsText }
        val hasAddressHint = !isImage && addressHintRegex.containsMatchIn(text)
        val hasHotelHint = !isImage && hotelHintRegex.containsMatchIn(text)
        val hasFoodHint = !isImage && foodHintRegex.containsMatchIn(text)
        val hasShoppingHint = !isImage && shoppingHintRegex.containsMatchIn(text)
        val hasMediaHint = !isImage && mediaHintRegex.containsMatchIn(text)

        val candidates = mutableListOf<RankedCandidate>()

        activeRules.forEachIndexed { baseIndex, rule ->
            if (rule.id in pinnedTextActionIds) return@forEachIndexed
            if (isImage && !rule.supportsImage) return@forEachIndexed
            if (!isImage && !rule.supportsText) return@forEachIndexed

            val uninstalled = isUninstalled(rule, installedPackages)
            if (onlyInstalled && uninstalled) return@forEachIndexed

            var pinPriority = 0
            var reason = defaultReasonFor(rule, isImage)

            if (!isImage && !uninstalled) {
                when {
                    hasTaobaoCode && rule.id == "taobao" -> {
                        pinPriority = 100
                        reason = "识别到淘口令"
                    }

                    hasJdCode && rule.id == "jd" -> {
                        pinPriority = 100
                        reason = "识别到京东口令"
                    }

                    hasUrl && rule.id == "browser" -> {
                        pinPriority = 99
                        reason = "打开链接"
                    }

                    hasUrl && !browserEnabled && isUrlAwareBrowser(rule) -> {
                        pinPriority = 98
                        reason = "打开链接"
                    }

                    hasAddressHint && rule.category == IntentCategory.NAVIGATION -> {
                        pinPriority = 95
                        reason = "导航直达"
                    }

                    hasHotelHint && rule.category == IntentCategory.TRAVEL -> {
                        pinPriority = 93
                        reason = "查酒店 / 攻略"
                    }

                    hasFoodHint && rule.category == IntentCategory.FOOD -> {
                        pinPriority = 92
                        reason = "点外卖 / 找美食"
                    }

                    hasShoppingHint && rule.category == IntentCategory.SHOPPING -> {
                        pinPriority = 91
                        reason = "搜商品"
                    }

                    hasMediaHint && rule.category == IntentCategory.MEDIA -> {
                        pinPriority = 90
                        reason = "看视频 / 听歌 / 阅读"
                    }
                }
            }

            if (uninstalled) {
                pinPriority = -1
                reason = "$reason（未安装）"
            }

            candidates += RankedCandidate(
                rule = rule,
                pinPriority = pinPriority,
                baseIndex = baseIndex,
                reason = reason
            )
        }

        val sorted = candidates.sortedWith(
            compareByDescending<RankedCandidate> { it.pinPriority }
                .thenBy { it.baseIndex }
        )

        val total = sorted.size
        val step = if (total <= 1) {
            0f
        } else {
            ((0.99f - 0.20f) / (total - 1)).coerceAtMost(0.03f)
        }

        return sorted.mapIndexed { idx, item ->
            val confidence = (0.99f - idx * step).coerceIn(0.20f, 0.99f)
            RouteMatch(
                rule = item.rule,
                queryText = text,
                confidence = confidence,
                reason = item.reason
            )
        }
    }

    private fun defaultReasonFor(rule: RouteRule, isImage: Boolean): String = when {
        rule.id == "bigbang" -> "分词拆分"
        rule.id == "copy" -> "复制到剪贴板"
        isImage && rule.id == "gallery" -> "保存到相册"
        rule.id == "gemini" -> if (isImage) "发图问 Gemini" else "发送到 Gemini"
        rule.id == "deepseek" -> "发送到 DeepSeek"
        rule.id == "wechat" -> if (isImage) "发送给微信好友" else "转发到微信"
        isImage && rule.id == "xhs" -> "小红书搜图 / 发布"
        isImage && rule.category == IntentCategory.SHOPPING -> "搜同款"
        isImage && isUrlAwareBrowser(rule) -> "浏览器识图"
        rule.id == "xhs" -> "小红书搜索"
        isUrlAwareBrowser(rule) -> "网页搜索"
        rule.id == "netease" -> "网易云搜歌"
        rule.id == "piliplus" -> "PiliPlus 搜索"
        rule.id == "coolapk" -> "酷安搜索"
        rule.id == "qq" -> "发送给 QQ 好友"
        rule.id == "notes" -> "存为小米笔记"
        rule.id == "doubao" || rule.id == "rikkahub" -> "发送到 ${rule.name}"
        rule.id == "dianping" -> "大众点评搜索"
        else -> "直达打开"
    }

    private fun isUrlAwareBrowser(rule: RouteRule): Boolean =
        rule.id in urlAwareBrowserIds || rule.packageName in browserPackages

    private fun isUninstalled(rule: RouteRule, installedPackages: Set<String>?): Boolean {
        if (installedPackages.isNullOrEmpty()) return false
        if (rule.id in alwaysAvailableIds || rule.packageName.isBlank()) return false
        return rule.packageName !in installedPackages
    }

    fun buildTargetUri(rule: RouteRule, query: String): String {
        val trimmed = query.trim()
        if (isUrlAwareBrowser(rule)) {
            val extractedUrl = UrlExtractor.extractFirstUrl(trimmed)
            if (extractedUrl != null) {
                return extractedUrl
            }
        }
        return rule.schemeTemplate.replace("{q}", encodeQueryParam(trimmed))
    }

    fun cleanShoppingQuery(raw: String): String {
        val trimmed = raw.trim()
        val stripped = trimmed.replace(taobaoCodeRegex, " ")
            .replace(Regex("""\s+"""), " ")
            .trim()
        return stripped.ifBlank { trimmed }
    }

    internal fun encodeQueryParam(value: String): String =
        URLEncoder.encode(value, Charsets.UTF_8.name()).replace("+", "%20")
}
