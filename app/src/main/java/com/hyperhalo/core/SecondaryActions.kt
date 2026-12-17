package com.hyperhalo.core

/**
 * One entry of the secondary bubble capsule that expands after hovering a dock slot for ~0.5s.
 *
 * @param copyBeforeLaunch text silently copied to the clipboard before launching (e.g. an address for apps
 * that cannot take it through a deep link).
 */
data class SubAction(
    val id: String,
    val label: String,
    val match: RouteMatch,
    val copyBeforeLaunch: String? = null
)

/**
 * Pure resolver that decides which secondary actions a hovered dock target offers.
 *  - Address text hovering a navigation app  -> taxi / route planning in other map and ride apps.
 *  - Image containing a QR code              -> open the decoded content in WeChat / Alipay / browser / copy.
 */
object SecondaryActions {
    private const val PKG_DIDI = "com.sdu.didi.psnger"
    private const val PKG_AMAP = "com.autonavi.minimap"
    private const val PKG_BAIDU_MAP = "com.baidu.BaiduMap"
    private const val PKG_WECHAT = "com.tencent.mm"
    private const val MAX_ADDRESS_CHARS = 120

    private val noSecondaryRuleIds = setOf("bigbang", "gallery", "copy", "calendar")
    private val imageTypes = setOf(
        PayloadType.IMAGE, PayloadType.SCREENSHOT, PayloadType.GIF, PayloadType.LIVE_PHOTO
    )
    private val webUrlRegex = Regex("""^https?://\S+$""", RegexOption.IGNORE_CASE)

    fun resolve(parent: RouteMatch, payload: PortalPayload, qrText: String?): List<SubAction> {
        val rule = parent.rule
        if (rule.id in noSecondaryRuleIds || rule.schemeTemplate.startsWith("action://")) {
            return emptyList()
        }
        val isImagePayload = payload.type in imageTypes && !payload.imagePath.isNullOrBlank()
        return when {
            isImagePayload -> qrActions(qrText)
            rule.category == IntentCategory.NAVIGATION -> {
                val address = parent.queryText.ifBlank { payload.text }.trim().take(MAX_ADDRESS_CHARS)
                taxiActions(address).filter { it.match.rule.packageName != rule.packageName }
            }
            else -> emptyList()
        }
    }

    fun isWebUrl(text: String): Boolean = webUrlRegex.matches(text.trim())

    internal fun taxiActions(address: String): List<SubAction> {
        if (address.isBlank()) return emptyList()
        fun match(rule: RouteRule) = RouteMatch(
            rule = rule,
            queryText = address,
            confidence = 1f,
            reason = "二级菜单",
            manualSelection = true
        )
        return listOf(
            SubAction(
                id = "taxi_didi",
                label = "滴滴打车",
                match = match(
                    RouteRule(
                        id = "taxi_didi",
                        name = "滴滴出行",
                        packageName = PKG_DIDI,
                        category = IntentCategory.NAVIGATION,
                        schemeTemplate = "diditaxi://"
                    )
                ),
                copyBeforeLaunch = address
            ),
            SubAction(
                id = "route_amap",
                label = "高德路线",
                match = match(
                    RouteRule(
                        id = "route_amap",
                        name = "高德路线",
                        packageName = PKG_AMAP,
                        category = IntentCategory.NAVIGATION,
                        schemeTemplate = "amapuri://route/plan/?dname={q}&dev=0&t=0&sourceApplication=HyperHalo"
                    )
                )
            ),
            SubAction(
                id = "route_baidu",
                label = "百度路线",
                match = match(
                    RouteRule(
                        id = "route_baidu",
                        name = "百度路线",
                        packageName = PKG_BAIDU_MAP,
                        category = IntentCategory.NAVIGATION,
                        schemeTemplate = "baidumap://map/direction?destination={q}&mode=driving&src=HyperHalo"
                    )
                )
            )
        )
    }

    internal fun qrActions(qrText: String?): List<SubAction> {
        val content = qrText?.trim().orEmpty()
        if (content.isEmpty()) return emptyList()
        val isUrl = isWebUrl(content)

        fun match(rule: RouteRule) = RouteMatch(
            rule = rule,
            queryText = content,
            confidence = 1f,
            reason = "二维码内容",
            manualSelection = true
        )

        // Regex rules pass the decoded content through untouched via {1}.
        fun passthroughRule(id: String, name: String, pkg: String, template: String) = RouteRule(
            id = id,
            name = name,
            packageName = pkg,
            category = IntentCategory.SOCIAL,
            schemeTemplate = template,
            kind = TargetKind.REGEX,
            matchRegex = "(?s)(.+)",
            extractGroup = 1
        )

        val actions = mutableListOf<SubAction>()
        if (isUrl) {
            actions += SubAction(
                id = "qr_wechat",
                label = "微信",
                match = match(passthroughRule("qr_wechat", "微信", PKG_WECHAT, "{1}"))
            )
        }
        actions += SubAction(
            id = "qr_alipay",
            label = "支付宝",
            match = match(
                passthroughRule(
                    id = "qr_alipay",
                    name = "支付宝",
                    pkg = "com.eg.android.AlipayGphone",
                    template = "alipays://platformapi/startapp?saId=10000007&qrcode={1}"
                )
            )
        )
        actions += if (isUrl) {
            SubAction(
                id = "browser",
                label = "浏览器",
                match = match(passthroughRule("browser", "浏览器", "", "{1}"))
            )
        } else {
            SubAction(
                id = "browser",
                label = "搜索",
                match = match(
                    RouteRule(
                        id = "browser",
                        name = "浏览器",
                        packageName = "",
                        category = IntentCategory.SEARCH,
                        schemeTemplate = "https://www.bing.com/search?q={q}"
                    )
                )
            )
        }
        actions += SubAction(
            id = "qr_copy",
            label = "复制",
            match = match(
                RouteRule(
                    id = "copy",
                    name = "复制",
                    packageName = "",
                    category = IntentCategory.SEARCH,
                    schemeTemplate = "action://copy_text"
                )
            )
        )
        return actions
    }
}
