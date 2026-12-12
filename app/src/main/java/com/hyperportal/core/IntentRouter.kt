package com.hyperportal.core

import java.net.URLEncoder

/**
 * Fast local intent router with installed-app filtering and Gemini / DeepSeek first-class support.
 */
object IntentRouter {

    private val taobaoCodeRegex = Regex("""[￥₤₴€$][\w]{8,14}[￥₤₴€$]|tb\.cn|m\.tb\.cn""")
    private val jdCodeRegex = Regex("""3\.cn|jd\.com|京东口令""")
    private val urlRegex = Regex("""https?://\S+""")
    private val addressHintRegex = Regex("""(省|市|区|县|街道|路|大道|广场|中心|大厦|酒店|站|机场|地铁|万科|车公庙|万象城|城|湾|商场|购物|公园|医院|学校|大学|小区|花园|馆|院|店|碰面|见面|口附近|导航|怎么去|多久|位置|地址|高德|百度)""")
    private val hotelHintRegex = Regex("""(酒店|民宿|宾馆|住宿|订房|攻略|附近住)""")
    private val foodHintRegex = Regex("""(吃什么|去哪吃|外卖|麦当劳|肯德基|奶茶|火锅|烧烤|点餐|套餐|鸡丁|探鱼)""")
    private val mediaHintRegex = Regex("""(电视剧|电影|动漫|番剧|小说|听歌|音乐|更新了|好看|修仙|庆余年|渡口|视频|歌|单曲|专辑|歌手|网易云|游戏|攻略|b站|up主|插画)""")
    private val shoppingHintRegex = Regex("""(同款|买一个|推荐一款|猫砂盆|显卡|耳机|手机|电脑|性价比|优惠|淘宝|京东|闲鱼)""")

    private val alwaysAvailableIds = setOf("browser", "gallery")
    private val urlAwareBrowserIds = setOf("browser", "chrome", "quark", "edge")

    val builtInRules: List<RouteRule> = listOf(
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
            schemeTemplate = "androidamap://poi?sourceApplication=HyperPortal&keywords={q}"
        ),
        RouteRule(
            id = "baidumap",
            name = "百度地图",
            packageName = "com.baidu.BaiduMap",
            category = IntentCategory.NAVIGATION,
            schemeTemplate = "baidumap://map/place/search?query={q}&src=HyperPortal"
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
            packageName = "com.android.browser",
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

    /**
     * Stage 1: Instant local routing (< 30ms).
     * When [onlyInstalled] is true and [installedPackages] is non-empty, uninstalled apps
     * (except fallback browser) are excluded so the icon dock stays clean.
     */
    fun matchLocal(
        payload: PortalPayload,
        installedPackages: Set<String>? = null,
        onlyInstalled: Boolean = false
    ): List<RouteMatch> {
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

            val uninstalled = isUninstalled(rule, installedPackages)
            if (onlyInstalled && uninstalled) continue

            var score = 0.25f
            var reason = "直达打开"

            when {
                isImage && rule.id == "gallery" -> {
                    score = 0.98f
                    reason = "保存到相册"
                }

                rule.id == "gemini" -> {
                    score = if (isImage) 0.96f else 0.90f
                    reason = if (isImage) "发图问 Gemini" else "发送到 Gemini"
                }

                rule.id == "deepseek" -> {
                    score = if (isImage) 0.86f else 0.82f
                    reason = "发送到 DeepSeek"
                }

                isImage && rule.id == "wechat" -> {
                    score = 0.94f
                    reason = "发送给微信好友"
                }

                isImage && rule.id == "xhs" -> {
                    score = 0.91f
                    reason = "小红书搜图 / 发布"
                }

                isImage && rule.category == IntentCategory.SHOPPING -> {
                    score = 0.89f
                    reason = "搜同款"
                }

                isImage && rule.id in urlAwareBrowserIds -> {
                    score = 0.80f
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

                urlRegex.containsMatchIn(text) && rule.id in urlAwareBrowserIds -> {
                    score = if (rule.id == "quark") 0.97f else 0.96f
                    reason = "打开链接"
                }

                hotelHintRegex.containsMatchIn(text) && rule.category == IntentCategory.TRAVEL -> {
                    score = 0.93f
                    reason = "查酒店 / 攻略"
                }

                addressHintRegex.containsMatchIn(text) && rule.category == IntentCategory.NAVIGATION -> {
                    score = 0.95f
                    reason = "导航直达"
                }

                foodHintRegex.containsMatchIn(text) && rule.category == IntentCategory.FOOD -> {
                    score = 0.92f
                    reason = "点外卖 / 找美食"
                }

                mediaHintRegex.containsMatchIn(text) && rule.category == IntentCategory.MEDIA -> {
                    score = 0.91f
                    reason = "看视频 / 听歌 / 阅读"
                }

                shoppingHintRegex.containsMatchIn(text) && rule.category == IntentCategory.SHOPPING -> {
                    score = 0.91f
                    reason = "搜商品"
                }

                rule.id == "wechat" -> {
                    score = 0.65f
                    reason = "转发到微信"
                }

                rule.id == "xhs" -> {
                    score = 0.62f
                    reason = "小红书搜索"
                }

                rule.id == "quark" || rule.id == "browser" || rule.id == "edge" -> {
                    score = 0.58f
                    reason = "网页搜索"
                }

                rule.id == "netease" -> {
                    score = 0.56f
                    reason = "网易云搜歌"
                }

                rule.id == "piliplus" -> {
                    score = 0.55f
                    reason = "PiliPlus 搜索"
                }

                rule.id == "coolapk" -> {
                    score = 0.54f
                    reason = "酷安搜索"
                }

                rule.id == "qq" -> {
                    score = 0.53f
                    reason = "发送给 QQ 好友"
                }

                rule.id == "notes" -> {
                    score = 0.52f
                    reason = "存为小米笔记"
                }

                rule.id == "doubao" || rule.id == "rikkahub" -> {
                    score = 0.51f
                    reason = "发送到 ${rule.name}"
                }

                rule.id == "dianping" -> {
                    score = 0.50f
                    reason = "大众点评搜索"
                }
            }

            if (uninstalled) {
                score *= 0.25f
                reason = "$reason（未安装）"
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
    }

    /** Stage 2: Merge async AI semantic refinement into existing ranked matches (optional). */
    fun mergeAiResult(
        localMatches: List<RouteMatch>,
        aiCard: AiActionCard,
        installedPackages: Set<String>? = null
    ): List<RouteMatch> {
        val activeRulesById = allRules().filter { it.enabled }.associateBy { it.id }
        val refinedEntity = aiCard.entity.ifBlank { localMatches.firstOrNull()?.queryText.orEmpty() }
        val result = mutableListOf<RouteMatch>()
        val seen = mutableSetOf<String>()

        aiCard.recommendedRuleIds.forEachIndexed { idx, id ->
            val rule = activeRulesById[id] ?: return@forEachIndexed
            if (seen.add(id)) {
                val uninstalled = isUninstalled(rule, installedPackages)
                val baseScore = 0.98f - idx * 0.02f
                result += RouteMatch(
                    rule = rule,
                    queryText = refinedEntity,
                    confidence = if (uninstalled) baseScore * 0.25f else baseScore,
                    reason = if (uninstalled) {
                        "提纯：${refinedEntity.take(10)}（未安装）"
                    } else {
                        "提纯：${refinedEntity.take(12)}"
                    }
                )
            }
        }

        for (match in localMatches) {
            if (seen.add(match.rule.id)) {
                result += match.copy(queryText = refinedEntity)
            }
        }
        return result.sortedByDescending { it.confidence }.take(8)
    }

    private fun isUninstalled(rule: RouteRule, installedPackages: Set<String>?): Boolean {
        if (installedPackages.isNullOrEmpty()) return false
        if (rule.id in alwaysAvailableIds || rule.packageName.isBlank()) return false
        return rule.packageName !in installedPackages
    }

    fun buildTargetUri(rule: RouteRule, query: String): String {
        val trimmed = query.trim()
        if (rule.id in urlAwareBrowserIds && urlRegex.containsMatchIn(trimmed)) {
            return urlRegex.find(trimmed)!!.value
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
