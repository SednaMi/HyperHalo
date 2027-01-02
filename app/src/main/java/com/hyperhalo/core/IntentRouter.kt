package com.hyperhalo.core

import java.net.URLEncoder

/**
 * Fast local intent router with installed-app filtering and Gemini / DeepSeek first-class support.
 */
object IntentRouter {

    private val taobaoCodeRegex = Regex("""[￥₤₴€$][\w]{8,14}[￥₤₴€$]|tb\.cn|m\.tb\.cn""")
    private val jdCodeRegex = Regex("""3\.cn|jd\.com|京东口令""")
    private val expressPrefixedRegex = Regex("""(?<![A-Za-z0-9])([A-Za-z]{2,4}\d{10,16})(?![A-Za-z0-9])""")
    private val expressPrefixStoplist = setOf(
        "ID", "NO", "QQ", "WX", "TEL", "UID", "PID", "OID", "HTTP", "ISBN", "ISSN",
        "CODE", "PASS", "PWD", "USER", "ROOM", "CARD", "BANK", "ACCT", "TIME", "DATE",
        "YEAR", "TEST", "DEMO", "TEMP", "NULL", "NONE", "TRUE", "FALSE"
    )
    private val expressS10Regex = Regex("""(?<![A-Za-z0-9])([A-Za-z]{2}\d{9}[A-Za-z]{2})(?![A-Za-z0-9])""")
    private val expressUpsRegex = Regex("""(?<![A-Za-z0-9])(1Z[0-9A-Za-z]{16})(?![A-Za-z0-9])""")
    private val expressStrictNumericRegex = Regex("""(?<![A-Za-z0-9])(77\d{13}|7[358]\d{12}|4[36]\d{13}|4[36]\d{11}|9[78]\d{11})(?![A-Za-z0-9])""")
    private val expressHintRegex = Regex(
        """快递|单号|运单|物流|包裹|签收|派送|派件|揽收|取件|菜鸟|顺丰|中通|圆通|申通|韵达|极兔|邮政|EMS|京东物流|德邦|跨越|丹鸟|丰网|百世|宅急送""",
        RegexOption.IGNORE_CASE
    )
    private val expressNumericCandidateRegex = Regex("""(?<![A-Za-z0-9])(\d{10,16})(?![A-Za-z0-9])""")
    private val mobileNumberRegex = Regex("""^1[3-9]\d{9}$""")
    private val unixMsTimestampRegex = Regex("""^1[5-9]\d{11}$""")
    private val addressHintRegex = Regex("""(省|市|区|县|街道|路|大道|广场|中心|大厦|酒店|站|机场|地铁|万科|车公庙|万象城|城|湾|商场|购物|公园|医院|学校|大学|小区|花园|馆|院|店|碰面|见面|口附近|导航|怎么去|多久|位置|地址|高德|百度)""")
    private val hotelHintRegex = Regex("""(酒店|民宿|宾馆|住宿|订房|攻略|附近住)""")
    private val foodHintRegex = Regex("""(吃什么|去哪吃|外卖|麦当劳|肯德基|奶茶|火锅|烧烤|点餐|套餐|鸡丁|探鱼)""")
    private val mediaHintRegex = Regex("""(电视剧|电影|动漫|番剧|小说|听歌|音乐|更新了|好看|修仙|庆余年|渡口|视频|歌|单曲|专辑|歌手|网易云|游戏|攻略|b站|up主|插画)""")
    private val shoppingHintRegex = Regex("""(同款|买一个|推荐一款|猫砂盆|显卡|耳机|手机|电脑|性价比|优惠|淘宝|京东|闲鱼)""")

    val alwaysAvailableIds: Set<String> = setOf("bigbang", "copy", "browser", "gallery", "calendar")
    val pinnedTextActionIds: Set<String> = setOf("bigbang", "copy")

    private data class CloudDriveAppSpec(
        val id: String,
        val name: String,
        val packageName: String,
        val hostRegex: Regex
    )

    private val cloudDriveSpecs = listOf(
        CloudDriveAppSpec("baidunetdisk", "百度网盘", "com.baidu.netdisk", Regex("""(?i)(?:^|//)(?:[^/]*\.)?pan\.baidu\.com/""")),
        CloudDriveAppSpec("quark", "夸克", "com.quark.browser", Regex("""(?i)(?:^|//)(?:[^/]*\.)?pan\.quark\.cn/""")),
        CloudDriveAppSpec("alipan", "阿里云盘", "com.alicloud.databox", Regex("""(?i)(?:^|//)(?:[^/]*\.)?(?:aliyundrive|alipan)\.com/""")),
        CloudDriveAppSpec("pan123", "123云盘", "com.pan123.app", Regex("""(?i)(?:^|//)(?:[^/]*\.)?(?:123pan\.(?:com|cn)|123684\.com|123865\.com|123912\.com)/""")),
        CloudDriveAppSpec("cloud189", "天翼云盘", "com.cn21.ecloud", Regex("""(?i)(?:^|//)(?:[^/]*\.)?cloud\.189\.cn/""")),
        CloudDriveAppSpec("xunlei", "迅雷", "com.xunlei.downloadprovider", Regex("""(?i)(?:^|//)(?:[^/]*\.)?pan\.xunlei\.com/"""))
    )

    private data class ExpressAppSpec(
        val id: String,
        val name: String,
        val packageName: String,
        val schemeTemplate: String,
        val prefixFilter: String? = null
    )

    private val expressAppSpecs = listOf(
        ExpressAppSpec("sf_express", "顺丰速运", "com.sf.activity", "action://share", prefixFilter = "SF"),
        ExpressAppSpec("cainiao", "菜鸟", "com.cainiao.wireless", "cainiao://guoguo.cn/search?mailNo={q}"),
        ExpressAppSpec("kuaidi100", "快递100", "com.Kingdee.Express", "kuaidi100://")
    )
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
        "taobao", "jd", "amap", "calendar", "xhs", "bilibili", "piliplus", "douyin",
        "netease", "qq", "tim", "notes", "quark", "chrome", "edge", "coolapk", "zhihu", "weibo"
    )

    val builtInRules: List<RouteRule> = listOf(
        RouteRule(
            id = "bigbang",
            name = "文字大爆炸",
            packageName = "",
            category = IntentCategory.SEARCH,
            schemeTemplate = "action://big_bang",
            supportsText = true,
            supportsImage = true
        ),
        RouteRule(
            id = "copy",
            name = "复制",
            packageName = "",
            category = IntentCategory.SOCIAL,
            schemeTemplate = "action://copy_text",
            supportsText = true,
            supportsImage = true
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
            schemeTemplate = "snssdk1128://search/result?keyword={q}",
            supportsImage = true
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
            schemeTemplate = "taptap://taptap.cn/search?kw={q}",
            supportsImage = true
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
            schemeTemplate = "https://github.com/search?q={q}",
            supportsImage = true
        ),
        RouteRule(
            id = "alipay",
            name = "支付宝",
            packageName = "com.eg.android.AlipayGphone",
            category = IntentCategory.SEARCH,
            schemeTemplate = "alipays://platformapi/startapp?appId=20001003&keyword={q}",
            supportsImage = true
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
            id = "tim",
            name = "TIM",
            packageName = "com.tencent.tim",
            category = IntentCategory.SOCIAL,
            schemeTemplate = "action://share",
            supportsText = true,
            supportsImage = true
        ),
        RouteRule(
            id = "calendar",
            name = "日历",
            packageName = "com.android.calendar",
            category = IntentCategory.SOCIAL,
            schemeTemplate = "action://create_calendar_event",
            supportsText = true,
            supportsImage = false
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
        ),
        // 正则直达预设（平时静默隐藏，不占常驻位；命中正则时自动浮现并置顶）
        RouteRule(
            id = "regex_bilibili_bv",
            name = "B站 BV 直达",
            packageName = "tv.danmaku.bili",
            category = IntentCategory.MEDIA,
            schemeTemplate = "bilibili://video/{1}",
            supportsText = true,
            supportsImage = false,
            kind = TargetKind.REGEX,
            matchRegex = """\b(BV[0-9A-Za-z]{10})\b""",
            extractGroup = 1,
            openInFreeform = true,
            hideWhenUnmatched = true,
            description = "自动识别文本中的 B 站 BV 号（如 BV1xx411c7mD），直接跳 B 站打开视频"
        )
    )

    fun allRules(
        discoveredShareApps: List<ShareTargetScanner.DiscoveredShareApp> = emptyList()
    ): List<RouteRule> {
        val disabled = PortalPrefs.settings.value.disabledRuleIds
        val baseRules = builtInRules + PortalPrefs.getCustomRules()
        if (discoveredShareApps.isEmpty()) {
            return baseRules.map { it.copy(enabled = it.id !in disabled) }
        }
        val discoveredByPkg = discoveredShareApps.associateBy { it.packageName }
        val coveredPackages = HashSet<String>(baseRules.size)
        val merged = ArrayList<RouteRule>(baseRules.size + discoveredShareApps.size)
        for (rule in baseRules) {
            val pkg = rule.packageName
            if (pkg.isNotBlank()) coveredPackages.add(pkg)
            val discovered = if (rule.kind == TargetKind.APP && pkg.isNotBlank()) {
                discoveredByPkg[pkg]
            } else {
                null
            }
            val upgraded = if (discovered != null && !rule.supportsImage && discovered.supportsImage) {
                rule.copy(supportsImage = true)
            } else {
                rule
            }
            merged.add(upgraded.copy(enabled = upgraded.id !in disabled))
        }
        for (discovered in discoveredShareApps) {
            if (discovered.packageName.isBlank() || discovered.packageName in coveredPackages) continue
            val rule = discovered.toRouteRule()
            merged.add(rule.copy(enabled = rule.id !in disabled))
        }
        return merged
    }

    fun orderedRules(
        customOrder: List<String> = PortalPrefs.settings.value.ruleOrderIds,
        discoveredShareApps: List<ShareTargetScanner.DiscoveredShareApp> = emptyList()
    ): List<RouteRule> {
        val rules = allRules(discoveredShareApps)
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
        val reason: String,
        val extractedGroups: List<String> = emptyList(),
        val queryOverride: String? = null
    )

    /**
     * Fixed bottom utility slots for text payloads ("bigbang", "copy").
     */
    fun pinnedTextMatches(payload: PortalPayload): List<RouteMatch> {
        if (payload.type != PayloadType.TEXT && !payload.hasText) return emptyList()
        val text = payload.text.trim().take(MAX_LOCAL_MATCH_CHARS)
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
     * Fixed bottom utility slots for both text and image ("bigbang", "copy").
     */
    fun pinnedUtilityMatches(payload: PortalPayload): List<RouteMatch> {
        if (payload.type == PayloadType.TEXT || (payload.type == PayloadType.LINK && !payload.hasImage)) {
            return pinnedTextMatches(payload)
        }
        if (!payload.hasImage) return emptyList()
        val text = payload.text.trim().take(MAX_LOCAL_MATCH_CHARS)
        val byId = allRules().filter { it.enabled }.associateBy { it.id }
        val results = mutableListOf<RouteMatch>()
        byId["bigbang"]?.takeIf { it.supportsImage }?.let { rule ->
            results += RouteMatch(
                rule = rule,
                queryText = text,
                confidence = 1.0f,
                reason = "图片识字 / 大爆炸"
            )
        }
        byId["copy"]?.let { rule ->
            results += RouteMatch(
                rule = rule,
                queryText = text,
                confidence = 1.0f,
                reason = "存入中转站"
            )
        }
        return results
    }

    /**
     * Stage 1: Instant local routing (< 30ms).
     * Follows custom or default rule order, with temporary smart-intent pinning for regex-direct
     * targets and high-signal text payloads (shopping codes, URLs, addresses, hotels, food, shopping, media).
     */
    fun matchLocal(
        payload: PortalPayload,
        installedPackages: Set<String>? = null,
        onlyInstalled: Boolean = false,
        customOrderOverride: List<String>? = null,
        discoveredShareApps: List<ShareTargetScanner.DiscoveredShareApp> = emptyList(),
        boostedRuleIds: List<String> = emptyList()
    ): List<RouteMatch> {
        val effectiveOrder = customOrderOverride ?: PortalPrefs.settings.value.ruleOrderIds
        val activeRules = orderedRules(effectiveOrder, discoveredShareApps).filter { it.enabled }
        val customCleanRules = PortalPrefs.getUrlCleanRules()
        val habitBoostPriorities: Map<String, Int> = if (boostedRuleIds.isEmpty()) {
            emptyMap()
        } else {
            val map = LinkedHashMap<String, Int>(2)
            boostedRuleIds
                .asSequence()
                .map { it.trim() }
                .filter { it.isNotEmpty() && it !in pinnedTextActionIds && it !in PortalUsageMemory.IGNORED_RULE_IDS }
                .distinct()
                .take(PortalUsageMemory.DEFAULT_MAX_BOOST)
                .forEachIndexed { idx, id ->
                    // Gentle habit boost: strictly below all strong intent pins (90..112),
                    // strictly above ordinary unpinned apps (0), preserving #1 > #2 order.
                    map[id] = 20 - idx
                }
            map
        }
        val text = payload.text.trim().take(MAX_LOCAL_MATCH_CHARS)
        val isImage = payload.type in setOf(
            PayloadType.IMAGE,
            PayloadType.SCREENSHOT,
            PayloadType.GIF,
            PayloadType.LIVE_PHOTO
        )

        val urlSpans = if (!isImage) UrlExtractor.findUrlSpans(text, customCleanRules) else emptyList()
        val cleanedUrl = urlSpans.firstOrNull()?.normalizedUrl
        val urlMaskedText = if (!isImage) UrlExtractor.maskUrlSpans(text, urlSpans) else ""
        val regexProbeText = if (!cleanedUrl.isNullOrBlank() && cleanedUrl !in text) {
            "$text\n$cleanedUrl"
        } else {
            text
        }

        val hasTaobaoCode = !isImage && taobaoCodeRegex.containsMatchIn(text)
        val hasJdCode = !isImage && jdCodeRegex.containsMatchIn(text)
        val hasUrl = !isImage && cleanedUrl != null
        val matchedCloudSpec = if (cleanedUrl != null) {
            cloudDriveSpecs.firstOrNull { it.hostRegex.containsMatchIn(cleanedUrl) }
        } else {
            null
        }
        val installedCloudSpec = matchedCloudSpec?.takeIf { spec ->
            installedPackages != null && spec.packageName in installedPackages
        }
        val matchedExpressNo = if (!isImage) {
            extractExpressNumberFromMasked(urlMaskedText)
        } else {
            null
        }
        val matchedPhone = if (!isImage) {
            SmartEntityExtractor.extractPhoneNumber(
                rawText = text,
                customCleanRules = customCleanRules,
                precomputedExpressNo = matchedExpressNo,
                precomputedUrlMasked = urlMaskedText
            )
        } else {
            null
        }
        val matchedMiniProgram = if (!isImage) {
            SmartEntityExtractor.extractWeChatMiniProgramLink(
                rawText = text,
                customCleanRules = customCleanRules,
                precomputedFirstUrl = cleanedUrl,
                hasPrecomputedFirstUrl = true
            )
        } else {
            null
        }
        val installedExpressSpec = if (matchedExpressNo != null && installedPackages != null) {
            expressAppSpecs.firstOrNull { spec ->
                (spec.prefixFilter == null || matchedExpressNo.startsWith(spec.prefixFilter, ignoreCase = true)) &&
                    spec.packageName in installedPackages
            }
        } else {
            null
        }
        val alipayInstalledForExpress = matchedExpressNo != null &&
            installedExpressSpec == null &&
            (installedPackages == null || "com.eg.android.AlipayGphone" in installedPackages) &&
            activeRules.any { it.id == "alipay" && it.supportsText }

        val browserEnabled = activeRules.any { it.id == "browser" && it.supportsText }
        val hasCalendarEvent = !isImage && CalendarEventExtractor.hasCalendarSignal(text)
        val hasAddressHint = !isImage && addressHintRegex.containsMatchIn(text)
        val hasHotelHint = !isImage && hotelHintRegex.containsMatchIn(text)
        val hasFoodHint = !isImage && foodHintRegex.containsMatchIn(text)
        val hasShoppingHint = !isImage && shoppingHintRegex.containsMatchIn(text)
        val hasMediaHint = !isImage && mediaHintRegex.containsMatchIn(text)

        val candidates = mutableListOf<RankedCandidate>()
        val activeRuleIds = activeRules.map { it.id }.toSet()
        // A rule the user explicitly disabled must not be resurrected by the dynamic candidates below.
        val disabledRuleIds = PortalPrefs.settings.value.disabledRuleIds

        if (matchedPhone != null) {
            if ("dial" !in activeRuleIds && "dial" !in disabledRuleIds) {
                candidates += RankedCandidate(
                    rule = RouteRule(
                        id = "dial",
                        name = "拨号",
                        packageName = "",
                        category = IntentCategory.SOCIAL,
                        schemeTemplate = "action://dial_phone",
                        supportsText = true,
                        supportsImage = false
                    ),
                    pinPriority = 112,
                    baseIndex = -4,
                    reason = "拨打电话",
                    queryOverride = matchedPhone
                )
            }
            if ("save_contact" !in activeRuleIds && "save_contact" !in disabledRuleIds) {
                candidates += RankedCandidate(
                    rule = RouteRule(
                        id = "save_contact",
                        name = "存联系人",
                        packageName = "",
                        category = IntentCategory.SOCIAL,
                        schemeTemplate = "action://save_contact",
                        supportsText = true,
                        supportsImage = false
                    ),
                    pinPriority = 111,
                    baseIndex = -3,
                    reason = "存入通讯录",
                    queryOverride = matchedPhone
                )
            }
        }

        if (installedCloudSpec != null && cleanedUrl != null &&
            installedCloudSpec.id !in activeRuleIds && installedCloudSpec.id !in disabledRuleIds
        ) {
            candidates += RankedCandidate(
                rule = RouteRule(
                    id = installedCloudSpec.id,
                    name = installedCloudSpec.name,
                    packageName = installedCloudSpec.packageName,
                    category = IntentCategory.SEARCH,
                    schemeTemplate = cleanedUrl,
                    supportsText = true,
                    supportsImage = false
                ),
                pinPriority = 110,
                baseIndex = -2,
                reason = "网盘直达",
                queryOverride = cleanedUrl
            )
        }

        if (installedExpressSpec != null && matchedExpressNo != null &&
            installedExpressSpec.id !in activeRuleIds && installedExpressSpec.id !in disabledRuleIds
        ) {
            candidates += RankedCandidate(
                rule = RouteRule(
                    id = installedExpressSpec.id,
                    name = installedExpressSpec.name,
                    packageName = installedExpressSpec.packageName,
                    category = IntentCategory.SEARCH,
                    schemeTemplate = installedExpressSpec.schemeTemplate,
                    supportsText = true,
                    supportsImage = false
                ),
                pinPriority = 110,
                baseIndex = -1,
                reason = "查快递",
                queryOverride = matchedExpressNo
            )
        }

        activeRules.forEachIndexed { baseIndex, rule ->
            if (rule.id in pinnedTextActionIds) return@forEachIndexed
            if (isImage && !rule.supportsImage) return@forEachIndexed
            if (!isImage && !rule.supportsText) return@forEachIndexed

            val uninstalled = isUninstalled(rule, installedPackages)
            if (onlyInstalled && uninstalled) return@forEachIndexed

            var pinPriority = 0
            var reason = defaultReasonFor(rule, isImage)
            var extractedGroups: List<String> = emptyList()
            var queryOverride: String? = null

            val pattern = rule.matchRegex?.takeIf { it.isNotBlank() }
            if (pattern != null) {
                val matched = if (!isImage && regexProbeText.isNotBlank()) {
                    runCatching { getCachedRegex(pattern).find(regexProbeText) }.getOrNull()
                } else {
                    null
                }
                if (matched != null) {
                    extractedGroups = matched.groupValues
                    if (!uninstalled) {
                        pinPriority = 110
                        reason = "正则直达"
                    }
                } else if (rule.hideWhenUnmatched || rule.kind == TargetKind.REGEX) {
                    // Silent standby when regex does not match
                    return@forEachIndexed
                }
            }

            if (pinPriority == 0 && !isImage && !uninstalled) {
                when {
                    matchedMiniProgram != null && rule.id == "wechat" -> {
                        pinPriority = 112
                        reason = if (!matchedMiniProgram.displayName.isNullOrBlank()) {
                            "打开小程序「${matchedMiniProgram.displayName}」"
                        } else {
                            "打开微信小程序"
                        }
                        queryOverride = matchedMiniProgram.rawLink
                    }

                    installedCloudSpec != null && rule.id == installedCloudSpec.id -> {
                        pinPriority = 110
                        reason = "网盘直达"
                    }

                    alipayInstalledForExpress && rule.id == "alipay" && matchedExpressNo != null -> {
                        pinPriority = 110
                        reason = "支付宝查快递"
                        queryOverride = matchedExpressNo
                    }

                    matchedExpressNo != null && installedExpressSpec == null && !alipayInstalledForExpress && rule.id == "browser" -> {
                        pinPriority = 105
                        reason = "查快递"
                        queryOverride = "https://m.kuaidi100.com/result.jsp?nu=$matchedExpressNo"
                    }

                    hasTaobaoCode && rule.id == "taobao" -> {
                        pinPriority = 100
                        reason = "识别到淘口令"
                    }

                    hasJdCode && rule.id == "jd" -> {
                        pinPriority = 100
                        reason = "识别到京东口令"
                    }

                    hasUrl && rule.id == "browser" -> {
                        pinPriority = if (matchedCloudSpec != null && installedCloudSpec == null) 105 else 99
                        reason = if (matchedCloudSpec != null && installedCloudSpec == null) "打开网盘链接" else "打开链接"
                    }

                    hasUrl && !browserEnabled && isUrlAwareBrowser(rule) -> {
                        pinPriority = 98
                        reason = "打开链接"
                    }

                    hasCalendarEvent && rule.id == "calendar" -> {
                        pinPriority = 96
                        reason = "创建日程"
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

            if (pinPriority == 0 && !uninstalled) {
                habitBoostPriorities[rule.id]?.let { boost ->
                    pinPriority = boost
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
                reason = reason,
                extractedGroups = extractedGroups,
                queryOverride = queryOverride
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
                queryText = item.queryOverride ?: text,
                confidence = confidence,
                reason = item.reason,
                extractedGroups = item.extractedGroups
            )
        }
    }

    /**
     * Multi-modal batch routing for Transfer Station selections (pure text, pure image, or mixed).
     * For mixed text + image batches:
     * - Preserves high-confidence text direct intents (phone, regex, cloud drive, express, URL, calendar)
     * - Prioritizes multimodal targets supporting both text and image (WeChat, QQ, Notes, AI, etc.)
     * - Retains "Save to Gallery" for the image subset instead of hiding it behind text routing
     */
    fun matchBatch(
        items: List<StashItem>,
        installedPackages: Set<String>? = null,
        onlyInstalled: Boolean = false,
        customOrderOverride: List<String>? = null,
        discoveredShareApps: List<ShareTargetScanner.DiscoveredShareApp> = emptyList()
    ): List<RouteMatch> {
        if (items.isEmpty()) return emptyList()
        val mergedText = TransferStationStore.mergeTexts(items)
        val imageItems = items.filter { it.kind == StashItemKind.IMAGE && !it.imagePath.isNullOrBlank() }
        val hasText = mergedText.isNotBlank()
        val hasImage = imageItems.isNotEmpty()
        val firstSourcePkg = items.firstOrNull { it.sourcePackage.isNotBlank() }?.sourcePackage.orEmpty()

        if (!hasImage) {
            val singleLinkType = if (items.size == 1 && items[0].payloadType == PayloadType.LINK) {
                PayloadType.LINK
            } else {
                PayloadType.TEXT
            }
            return matchLocal(
                payload = PortalPayload(
                    type = singleLinkType,
                    text = mergedText,
                    sourcePackage = firstSourcePkg
                ),
                installedPackages = installedPackages,
                onlyInstalled = onlyInstalled,
                customOrderOverride = customOrderOverride,
                discoveredShareApps = discoveredShareApps
            )
        }
        val firstImg = imageItems.first()
        if (!hasText) {
            return matchLocal(
                payload = PortalPayload(
                    type = firstImg.payloadType,
                    text = "",
                    imagePath = firstImg.imagePath,
                    sourcePackage = firstImg.sourcePackage
                ),
                installedPackages = installedPackages,
                onlyInstalled = onlyInstalled,
                customOrderOverride = customOrderOverride,
                discoveredShareApps = discoveredShareApps
            )
        }

        val textMatches = matchLocal(
            payload = PortalPayload(
                type = PayloadType.TEXT,
                text = mergedText,
                sourcePackage = firstSourcePkg
            ),
            installedPackages = installedPackages,
            onlyInstalled = onlyInstalled,
            customOrderOverride = customOrderOverride,
            discoveredShareApps = discoveredShareApps
        )
        val imageMatches = matchLocal(
            payload = PortalPayload(
                type = firstImg.payloadType,
                text = mergedText,
                imagePath = firstImg.imagePath,
                sourcePackage = firstImg.sourcePackage
            ),
            installedPackages = installedPackages,
            onlyInstalled = onlyInstalled,
            customOrderOverride = customOrderOverride,
            discoveredShareApps = discoveredShareApps
        )

        val highSignalTextReasons = setOf(
            "正则直达", "拨打电话", "存入通讯录", "网盘直达", "支付宝查快递",
            "查快递", "识别到淘口令", "识别到京东口令", "打开网盘链接", "打开链接",
            "创建日程", "打开微信小程序"
        )

        data class BatchCandidate(
            val match: RouteMatch,
            val tier: Int,
            val orderIndex: Int
        )

        val mergedById = LinkedHashMap<String, BatchCandidate>()
        var seqIdx = 0

        fun offer(match: RouteMatch, tier: Int) {
            val existing = mergedById[match.rule.id]
            if (existing == null || tier > existing.tier) {
                mergedById[match.rule.id] = BatchCandidate(
                    match = match,
                    tier = tier,
                    orderIndex = existing?.orderIndex ?: seqIdx++
                )
            }
        }

        for (m in textMatches) {
            val isUninstalled = m.reason.endsWith("（未安装）")
            val isHighSignal = !isUninstalled && (
                m.reason in highSignalTextReasons || m.reason.startsWith("打开小程序「")
                )
            val isMultimodal = !isUninstalled && m.rule.supportsText && m.rule.supportsImage
            val tier = when {
                isHighSignal -> 3
                isMultimodal -> 2
                isUninstalled -> -1
                else -> 0
            }
            offer(m, tier)
        }

        for (m in imageMatches) {
            val isUninstalled = m.reason.endsWith("（未安装）")
            val isGallery = m.rule.id == "gallery" || m.rule.schemeTemplate == "action://save_gallery"
            val isMultimodal = !isUninstalled && m.rule.supportsText && m.rule.supportsImage
            val tier = when {
                isMultimodal -> 2
                isGallery && !isUninstalled -> 1
                isUninstalled -> -1
                else -> 0
            }
            val effectiveMatch = if (m.queryText.isBlank()) m.copy(queryText = mergedText) else m
            offer(effectiveMatch, tier)
        }

        val sorted = mergedById.values.sortedWith(
            compareByDescending<BatchCandidate> { it.tier }
                .thenBy { it.orderIndex }
        )
        val total = sorted.size
        val step = if (total <= 1) {
            0f
        } else {
            ((0.99f - 0.20f) / (total - 1)).coerceAtMost(0.03f)
        }
        return sorted.mapIndexed { idx, item ->
            val confidence = (0.99f - idx * step).coerceIn(0.20f, 0.99f)
            item.match.copy(confidence = confidence)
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
        rule.id == "tim" -> "发送给 TIM 好友"
        rule.id == "calendar" -> "创建日历日程"
        rule.id == "notes" -> "存为小米笔记"
        rule.id == "doubao" || rule.id == "rikkahub" -> "发送到 ${rule.name}"
        rule.id == "dianping" -> "大众点评搜索"
        rule.schemeTemplate == "action://share" -> if (isImage) "分享图片到 ${rule.name}" else "分享到 ${rule.name}"
        else -> "直达打开"
    }

    private fun isUrlAwareBrowser(rule: RouteRule): Boolean =
        rule.id in urlAwareBrowserIds || rule.packageName in browserPackages

    private fun isUninstalled(rule: RouteRule, installedPackages: Set<String>?): Boolean {
        if (installedPackages.isNullOrEmpty()) return false
        if (rule.id in alwaysAvailableIds || rule.packageName.isBlank()) return false
        return rule.packageName !in installedPackages
    }

    fun buildTargetUri(
        rule: RouteRule,
        query: String,
        extractedGroups: List<String> = emptyList(),
        manualSelection: Boolean = false
    ): String {
        val trimmed = query.trim()
        val customCleanRules = PortalPrefs.getUrlCleanRules()

        // Regex-direct template substitution ({1}, {2}, {0}, {match}, {q})
        val effectiveGroups = if (extractedGroups.isNotEmpty()) {
            extractedGroups
        } else {
            rule.matchRegex?.takeIf { it.isNotBlank() }?.let { pat ->
                runCatching { getCachedRegex(pat).find(trimmed)?.groupValues }.getOrNull()
            }.orEmpty()
        }
        if (effectiveGroups.isNotEmpty() && !rule.matchRegex.isNullOrBlank()) {
            val primaryVal = effectiveGroups.getOrNull(rule.extractGroup)
                ?: effectiveGroups.firstOrNull().orEmpty()
            val tpl = rule.schemeTemplate.trim()
            if (tpl == "{0}" || tpl == "{1}" || tpl == "{match}" || tpl == "{q}") {
                // Bare {0}/{1} mean that exact capture group; {match}/{q} mean the configured extractGroup.
                val direct = when (tpl) {
                    "{0}" -> effectiveGroups.getOrNull(0)
                    "{1}" -> effectiveGroups.getOrNull(1)
                    else -> null
                } ?: primaryVal
                return if (direct.startsWith("http://", ignoreCase = true) ||
                    direct.startsWith("https://", ignoreCase = true) ||
                    direct.contains("://")
                ) {
                    direct
                } else {
                    UrlExtractor.normalizeUrl(direct)
                }
            }
            // Single pass so that substituted (user-controlled) text is never re-scanned for placeholders.
            return templatePlaceholderRegex.replace(tpl) { m ->
                val key = m.groupValues[1]
                val value = when {
                    key == "match" || key == "q" -> primaryVal
                    else -> key.toIntOrNull()?.let { effectiveGroups.getOrNull(it) } ?: return@replace m.value
                }
                encodeQueryParam(value)
            }
        }

        if (isUrlAwareBrowser(rule)) {
            if (manualSelection) {
                // Manual BigBang selection has highest priority: only open directly if the
                // selected text itself IS a URL (including stitched URL fragments); otherwise search.
                val directUrl = UrlExtractor.resolveDirectUrl(trimmed, customCleanRules)
                if (directUrl != null) return directUrl
            } else {
                val extractedUrl = UrlExtractor.extractFirstUrl(trimmed, customCleanRules)
                if (extractedUrl != null) {
                    return extractedUrl
                }
            }
        }
        return rule.schemeTemplate.replace("{q}", encodeQueryParam(trimmed))
    }

    private const val MAX_LOCAL_MATCH_CHARS = 4096
    private val templatePlaceholderRegex = Regex("""\{(match|q|\d+)\}""")
    private const val MAX_REGEX_CACHE_SIZE = 64
    private val whitespaceCollapseRegex = Regex("""\s+""")
    private val compiledRegexCacheLock = Any()
    private val compiledRegexCache = object : LinkedHashMap<String, Regex>(MAX_REGEX_CACHE_SIZE + 1, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Regex>?): Boolean =
            size > MAX_REGEX_CACHE_SIZE
    }

    private fun getCachedRegex(pattern: String): Regex {
        synchronized(compiledRegexCacheLock) {
            compiledRegexCache[pattern]?.let { return it }
        }
        val compiled = Regex(pattern, RegexOption.IGNORE_CASE)
        synchronized(compiledRegexCacheLock) {
            compiledRegexCache[pattern] = compiled
        }
        return compiled
    }

    fun cleanShoppingQuery(raw: String): String {
        val trimmed = raw.trim()
        val stripped = trimmed.replace(taobaoCodeRegex, " ")
            .replace(whitespaceCollapseRegex, " ")
            .trim()
        return stripped.ifBlank { trimmed }
    }

    internal fun extractExpressNumber(
        text: String,
        customCleanRules: List<UrlCleanRule> = emptyList()
    ): String? {
        if (text.isBlank()) return null
        val bounded = if (text.length > MAX_LOCAL_MATCH_CHARS) text.substring(0, MAX_LOCAL_MATCH_CHARS) else text
        val urlSpans = UrlExtractor.findUrlSpans(bounded, customCleanRules)
        val maskedText = UrlExtractor.maskUrlSpans(bounded, urlSpans)
        return extractExpressNumberFromMasked(maskedText)
    }

    internal fun extractExpressNumberFromMasked(maskedText: String): String? {
        if (maskedText.isBlank()) return null

        for (match in expressPrefixedRegex.findAll(maskedText)) {
            val value = match.groupValues[1]
            val prefix = value.takeWhile { it.isLetter() }.uppercase()
            if (prefix !in expressPrefixStoplist) {
                return value.uppercase()
            }
        }

        expressS10Regex.find(maskedText)?.groupValues?.getOrNull(1)?.let {
            return it.uppercase()
        }

        expressUpsRegex.find(maskedText)?.groupValues?.getOrNull(1)?.let {
            return it.uppercase()
        }

        expressStrictNumericRegex.find(maskedText)?.groupValues?.getOrNull(1)?.let {
            return it
        }

        if (expressHintRegex.containsMatchIn(maskedText)) {
            for (match in expressNumericCandidateRegex.findAll(maskedText)) {
                val digits = match.groupValues[1]
                if (!mobileNumberRegex.matches(digits) && !unixMsTimestampRegex.matches(digits)) {
                    return digits
                }
            }
        }

        return null
    }

    internal fun encodeQueryParam(value: String): String =
        URLEncoder.encode(value, Charsets.UTF_8.name()).replace("+", "%20")
}
