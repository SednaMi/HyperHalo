package com.hyperhalo.core

/**
 * One entry of the secondary bubble capsule that expands after hovering a dock slot for ~0.5s.
 *
 * @param copyBeforeLaunch text silently copied to the clipboard before launching (e.g. decoded QR content
 * for WeChat Scan).
 */
data class SubAction(
    val id: String,
    val label: String,
    val match: RouteMatch,
    val copyBeforeLaunch: String? = null,
    val copyToast: String? = null
)

/**
 * Pure resolver that decides which secondary actions a hovered dock target offers.
 *  - Image containing a QR code hovering WeChat -> open/scan the decoded QR content in WeChat.
 */
object SecondaryActions {
    private const val PKG_WECHAT = "com.tencent.mm"

    private val noSecondaryRuleIds = setOf("bigbang", "gallery", "copy", "calendar")
    private val noSecondarySchemes = setOf(
        "action://big_bang",
        "action://copy_text",
        "action://save_gallery",
        "action://create_calendar_event"
    )
    private val imageTypes = setOf(
        PayloadType.IMAGE, PayloadType.SCREENSHOT, PayloadType.GIF, PayloadType.LIVE_PHOTO
    )
    private val wechatDirectQrRegex = Regex("""^(?:weixin://\S+|https?://weixin\.qq\.com/r/\S+)$""", RegexOption.IGNORE_CASE)

    fun isWeChatRule(rule: RouteRule): Boolean =
        rule.packageName == PKG_WECHAT || rule.id == "wechat"

    fun resolve(
        parent: RouteMatch,
        payload: PortalPayload,
        qrText: String?,
        installedPackages: Set<String> = emptySet()
    ): List<SubAction> {
        val rule = parent.rule
        if (rule.id in noSecondaryRuleIds || rule.schemeTemplate in noSecondarySchemes) {
            return emptyList()
        }
        if (!isWeChatRule(rule)) {
            return emptyList()
        }
        val isImagePayload = payload.type in imageTypes && !payload.imagePath.isNullOrBlank()
        if (!isImagePayload) {
            return emptyList()
        }
        return wechatQrActions(qrText, installedPackages)
    }

    private fun isAppAvailable(pkg: String, installedPackages: Set<String>): Boolean =
        installedPackages.isEmpty() || pkg.isBlank() || pkg in installedPackages

    internal fun wechatQrActions(
        qrText: String?,
        installedPackages: Set<String> = emptySet()
    ): List<SubAction> {
        val content = qrText?.trim().orEmpty()
        if (content.isEmpty() || !isAppAvailable(PKG_WECHAT, installedPackages)) {
            return emptyList()
        }

        fun match(rule: RouteRule, query: String = content) = RouteMatch(
            rule = rule,
            queryText = query,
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

        return if (wechatDirectQrRegex.matches(content)) {
            val normalized = if (content.startsWith("https://weixin.qq.com/r/", ignoreCase = true)) {
                "http://" + content.substring("https://".length)
            } else {
                content
            }
            listOf(
                SubAction(
                    id = "qr_wechat",
                    label = "微信打开",
                    match = match(passthroughRule("qr_wechat", "微信", PKG_WECHAT, "{1}"), query = normalized)
                )
            )
        } else {
            listOf(
                SubAction(
                    id = "qr_wechat",
                    label = "微信扫码",
                    match = match(
                        RouteRule(
                            id = "qr_wechat",
                            name = "微信扫码",
                            packageName = PKG_WECHAT,
                            category = IntentCategory.SOCIAL,
                            schemeTemplate = "action://wechat_scan"
                        )
                    ),
                    copyBeforeLaunch = content,
                    copyToast = "正在打开微信识别二维码"
                )
            )
        }
    }
}
