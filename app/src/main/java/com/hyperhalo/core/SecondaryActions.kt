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
    val copyToast: String? = null,
    val preservePayloadType: Boolean = false
)

/**
 * Pure resolver that decides which secondary actions a hovered dock target offers.
 *  - Image containing a QR code hovering WeChat -> open/scan the decoded QR content in WeChat.
 *  - Apps exposing multiple ACTION_SEND targets (or a distinct text share action) -> direct share menu.
 */
object SecondaryActions {
    const val SCHEME_STASH_TRANSFER = "action://stash_transfer"
    const val MAX_SUB_ACTIONS = 15
    private const val PKG_WECHAT = "com.tencent.mm"

    private val whitespaceRegex = Regex("""\s+""")

    private val noSecondaryRuleIds = setOf("bigbang", "stash", "gallery", "calendar")
    private val noSecondarySchemes = setOf(
        "action://big_bang",
        SCHEME_STASH_TRANSFER,
        "action://save_gallery",
        "action://create_calendar_event"
    )
    private val imageTypes = setOf(
        PayloadType.IMAGE, PayloadType.SCREENSHOT, PayloadType.GIF, PayloadType.LIVE_PHOTO
    )
    private val wechatDirectQrRegex = Regex("""^(?:weixin://\S+|https?://weixin\.qq\.com/r/\S+)$""", RegexOption.IGNORE_CASE)

    fun isWeChatRule(rule: RouteRule): Boolean =
        rule.packageName == PKG_WECHAT || rule.id == "wechat"

    fun isDialRule(rule: RouteRule): Boolean =
        rule.id == "dial" || rule.schemeTemplate == "action://dial_phone"

    fun isCopyRule(rule: RouteRule): Boolean =
        rule.id == "copy" || rule.schemeTemplate == "action://copy_text"

    fun isStashRule(rule: RouteRule): Boolean =
        rule.id == "stash" || rule.schemeTemplate == SCHEME_STASH_TRANSFER

    fun isImagePayload(payload: PortalPayload): Boolean =
        payload.hasImage

    fun shouldImmediatelyStashOnCopy(
        rule: RouteRule,
        payload: PortalPayload,
        inBigBangTextMode: Boolean = false
    ): Boolean = !inBigBangTextMode && isCopyRule(rule) && isImagePayload(payload)

    fun shouldDirectStashForCollectedItems(
        items: List<StashItem>,
        fallbackPayload: PortalPayload,
        inBigBangTextMode: Boolean = false
    ): Boolean {
        if (inBigBangTextMode) return false
        if (items.isNotEmpty()) {
            return items.any { it.kind == StashItemKind.IMAGE && !it.imagePath.isNullOrBlank() }
        }
        return isImagePayload(fallbackPayload)
    }

    fun supportsDwell(rule: RouteRule): Boolean =
        isWeChatRule(rule) || isDialRule(rule)

    fun supportsDwell(
        rule: RouteRule,
        payload: PortalPayload,
        shareAppsByPackage: Map<String, ShareTargetScanner.DiscoveredShareApp>
    ): Boolean {
        if (rule.id in noSecondaryRuleIds || rule.schemeTemplate in noSecondarySchemes || isCopyRule(rule)) {
            return false
        }
        if (supportsDwell(rule)) return true
        val targets = shareTargetsFor(rule, payload, shareAppsByPackage)
        return filterShareTargetsToExpose(rule, payload, targets, emptySet()).isNotEmpty()
    }

    fun resolve(
        parent: RouteMatch,
        payload: PortalPayload,
        qrText: String?,
        installedPackages: Set<String> = emptySet(),
        shareTargets: List<ShareTargetScanner.ShareActivityTarget> = emptyList()
    ): List<SubAction> {
        val rule = parent.rule
        if (rule.id in noSecondaryRuleIds || rule.schemeTemplate in noSecondarySchemes || isCopyRule(rule)) {
            return emptyList()
        }
        if (isDialRule(rule)) {
            if (!payload.hasText) return emptyList()
            val phone = parent.queryText.trim().ifBlank {
                SmartEntityExtractor.extractPhoneNumber(payload.text).orEmpty()
            }
            if (phone.isEmpty()) return emptyList()
            return listOf(
                SubAction(
                    id = "phone_save_contact",
                    label = "存联系人",
                    match = RouteMatch(
                        rule = RouteRule(
                            id = "save_contact",
                            name = "存联系人",
                            packageName = "",
                            category = IntentCategory.SOCIAL,
                            schemeTemplate = "action://save_contact"
                        ),
                        queryText = phone,
                        confidence = 1f,
                        reason = "存入通讯录",
                        manualSelection = true
                    )
                ),
                SubAction(
                    id = "phone_copy",
                    label = "复制号码",
                    match = RouteMatch(
                        rule = RouteRule(
                            id = "copy",
                            name = "复制",
                            packageName = "",
                            category = IntentCategory.SOCIAL,
                            schemeTemplate = "action://copy_text"
                        ),
                        queryText = phone,
                        confidence = 1f,
                        reason = "复制号码",
                        manualSelection = true
                    )
                )
            )
        }

        val result = mutableListOf<SubAction>()
        if (isWeChatRule(rule) && payload.hasImage) {
            result += wechatQrActions(qrText, installedPackages)
        }

        val exposedTargets = filterShareTargetsToExpose(rule, payload, shareTargets, installedPackages)
        if (exposedTargets.isNotEmpty()) {
            val remaining = (MAX_SUB_ACTIONS - result.size).coerceAtLeast(0)
            val fallbackQuery = parent.queryText.ifBlank { payload.text.trim() }
            exposedTargets.take(remaining).forEachIndexed { idx, target ->
                val shortAct = target.activityName.substringAfterLast('.').ifBlank { "act" }
                val label = normalizeSubActionLabel(target.label, target.appName)
                result += SubAction(
                    id = "share_act_${idx}_$shortAct",
                    label = label,
                    match = RouteMatch(
                        rule = rule.copy(
                            schemeTemplate = "action://share",
                            supportsText = rule.supportsText || target.supportsText,
                            supportsImage = rule.supportsImage || target.supportsImage,
                            activityName = target.activityName
                        ),
                        queryText = fallbackQuery,
                        confidence = 1f,
                        reason = label,
                        manualSelection = true
                    ),
                    preservePayloadType = true
                )
            }
        }
        return result
    }

    private fun shareTargetsFor(
        rule: RouteRule,
        payload: PortalPayload,
        shareAppsByPackage: Map<String, ShareTargetScanner.DiscoveredShareApp>
    ): List<ShareTargetScanner.ShareActivityTarget> {
        val pkg = rule.packageName
        if (pkg.isBlank()) return emptyList()
        val app = shareAppsByPackage[pkg] ?: return emptyList()
        return if (payload.hasImage) app.imageActivities else app.textActivities
    }

    private fun filterShareTargetsToExpose(
        rule: RouteRule,
        payload: PortalPayload,
        shareTargets: List<ShareTargetScanner.ShareActivityTarget>,
        installedPackages: Set<String>
    ): List<ShareTargetScanner.ShareActivityTarget> {
        if (shareTargets.isEmpty()) return emptyList()
        val filtered = shareTargets.filter { target ->
            val supportsPayload = if (payload.hasImage) target.supportsImage else target.supportsText
            supportsPayload && isAppAvailable(target.packageName, installedPackages)
        }
        if (filtered.isEmpty()) return emptyList()
        if (filtered.size >= 2) return filtered
        if (!payload.hasImage && rule.schemeTemplate != "action://share") {
            val single = filtered[0]
            val cleanLabel = single.label.replace(whitespaceRegex, " ").trim()
            val cleanAppName = single.appName.replace(whitespaceRegex, " ").trim()
            val cleanRuleName = rule.name.replace(whitespaceRegex, " ").trim()
            if (cleanLabel.isNotBlank() &&
                !cleanLabel.equals(cleanAppName, ignoreCase = true) &&
                !cleanLabel.equals(cleanRuleName, ignoreCase = true)
            ) {
                return filtered
            }
        }
        return emptyList()
    }

    private fun normalizeSubActionLabel(label: String, appName: String): String =
        label.replace(whitespaceRegex, " ").trim()
            .ifBlank { appName.replace(whitespaceRegex, " ").trim() }
            .ifBlank { "分享" }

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
