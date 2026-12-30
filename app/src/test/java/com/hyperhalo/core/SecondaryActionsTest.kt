package com.hyperhalo.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SecondaryActionsTest {

    private fun rule(id: String, category: IntentCategory, pkg: String = "pkg.$id", scheme: String = "x://{q}") =
        RouteRule(id = id, name = id, packageName = pkg, category = category, schemeTemplate = scheme)

    private fun match(rule: RouteRule, query: String = "") =
        RouteMatch(rule = rule, queryText = query, confidence = 1f, reason = "t")

    private val textPayload = PortalPayload(type = PayloadType.TEXT, text = "北京市海淀区中关村大街1号")
    private val imagePayload = PortalPayload(type = PayloadType.IMAGE, imagePath = "/tmp/a.png")
    private val wechatRule = rule("wechat", IntentCategory.SOCIAL, "com.tencent.mm", scheme = "action://share")

    @Test
    fun navigationSlotsNeverHaveSecondaryMenu() {
        val amap = match(rule("amap", IntentCategory.NAVIGATION, "com.autonavi.minimap"), "地址：北京市海淀区中关村大街1号")
        val baidu = match(rule("baidumap", IntentCategory.NAVIGATION, "com.baidu.BaiduMap"), textPayload.text)
        val didi = match(rule("didi", IntentCategory.NAVIGATION, "com.sdu.didi.psnger"), textPayload.text)

        assertTrue(SecondaryActions.resolve(amap, textPayload, null).isEmpty())
        assertTrue(SecondaryActions.resolve(baidu, textPayload, null).isEmpty())
        assertTrue(SecondaryActions.resolve(didi, textPayload, null).isEmpty())
    }

    @Test
    fun nonWeChatSlotsWithQrImageHaveNoCapsule() {
        val qrUrl = "https://example.com/a?b=1&c=2"
        val browser = match(rule("browser", IntentCategory.SEARCH, ""))
        val edge = match(rule("edge", IntentCategory.SEARCH, "com.microsoft.emmx"))
        val alipay = match(rule("alipay", IntentCategory.SEARCH, "com.eg.android.AlipayGphone"))
        val qq = match(rule("qq", IntentCategory.SOCIAL, "com.tencent.mobileqq", scheme = "action://share"))
        val amap = match(rule("amap", IntentCategory.NAVIGATION, "com.autonavi.minimap"))

        assertTrue(SecondaryActions.resolve(browser, imagePayload, qrUrl).isEmpty())
        assertTrue(SecondaryActions.resolve(edge, imagePayload, qrUrl).isEmpty())
        assertTrue(SecondaryActions.resolve(alipay, imagePayload, qrUrl).isEmpty())
        assertTrue(SecondaryActions.resolve(qq, imagePayload, qrUrl).isEmpty())
        assertTrue(SecondaryActions.resolve(amap, imagePayload, qrUrl).isEmpty())
    }

    @Test
    fun actionSlotsNeverHaveCapsule() {
        val gallery = match(rule("gallery", IntentCategory.SEARCH, scheme = "action://save_gallery"))
        val bigbang = match(rule("bigbang", IntentCategory.SEARCH, scheme = "action://big_bang"))
        val calendar = match(rule("calendar", IntentCategory.SOCIAL, scheme = "action://create_calendar_event"))

        assertTrue(SecondaryActions.resolve(gallery, imagePayload, "https://a.b").isEmpty())
        assertTrue(SecondaryActions.resolve(bigbang, imagePayload, "https://a.b").isEmpty())
        assertTrue(SecondaryActions.resolve(calendar, imagePayload, "https://a.b").isEmpty())
    }

    @Test
    fun copySlotDoesNotUseSecondaryCapsuleForTextOrImage() {
        val copyRule = rule("copy", IntentCategory.SEARCH, pkg = "", scheme = "action://copy_text")
        assertFalse(SecondaryActions.supportsDwell(copyRule))
        assertTrue(SecondaryActions.isCopyRule(copyRule))
        assertTrue(SecondaryActions.isImagePayload(imagePayload))

        val textCopy = match(copyRule, "测试文本")
        assertTrue(SecondaryActions.resolve(textCopy, textPayload, null).isEmpty())

        val imageCopy = match(copyRule, "")
        assertTrue(SecondaryActions.resolve(imageCopy, imagePayload, null).isEmpty())

        val emptyCopy = match(copyRule, "")
        val emptyPayload = PortalPayload(type = PayloadType.TEXT, text = "   ")
        assertTrue(SecondaryActions.resolve(emptyCopy, emptyPayload, null).isEmpty())
    }

    @Test
    fun imageCopyAlwaysStashesImmediatelyExceptInBigBangTextMode() {
        val copyRule = rule("copy", IntentCategory.SEARCH, pkg = "", scheme = "action://copy_text")
        assertTrue(SecondaryActions.shouldImmediatelyStashOnCopy(copyRule, imagePayload, inBigBangTextMode = false))
        assertFalse(SecondaryActions.shouldImmediatelyStashOnCopy(copyRule, imagePayload, inBigBangTextMode = true))
        assertFalse(SecondaryActions.shouldImmediatelyStashOnCopy(copyRule, textPayload, inBigBangTextMode = false))
        assertFalse(SecondaryActions.shouldImmediatelyStashOnCopy(wechatRule, imagePayload, inBigBangTextMode = false))
    }

    @Test
    fun shouldDirectStashForCollectedItems_handlesTextImageAndMixed() {
        val textItem = StashItem(id = 1L, kind = StashItemKind.TEXT, text = "你好")
        val textItem2 = StashItem(id = 2L, kind = StashItemKind.TEXT, text = "世界")
        val imgItem = StashItem(
            id = 3L,
            kind = StashItemKind.IMAGE,
            imagePath = "/tmp/sample.png",
            payloadType = PayloadType.IMAGE
        )
        val imgItem2 = StashItem(
            id = 4L,
            kind = StashItemKind.IMAGE,
            imagePath = "/tmp/sample2.jpg",
            payloadType = PayloadType.IMAGE
        )

        assertFalse(SecondaryActions.shouldDirectStashForCollectedItems(listOf(textItem), textPayload))
        assertFalse(SecondaryActions.shouldDirectStashForCollectedItems(listOf(textItem, textItem2), textPayload))
        assertTrue(SecondaryActions.shouldDirectStashForCollectedItems(listOf(imgItem), imagePayload))
        assertTrue(SecondaryActions.shouldDirectStashForCollectedItems(listOf(imgItem, imgItem2), imagePayload))
        assertTrue(SecondaryActions.shouldDirectStashForCollectedItems(listOf(textItem, imgItem), textPayload))
        assertTrue(SecondaryActions.shouldDirectStashForCollectedItems(listOf(imgItem, textItem), imagePayload))
        assertFalse(SecondaryActions.shouldDirectStashForCollectedItems(listOf(textItem, imgItem), textPayload, inBigBangTextMode = true))
        assertTrue(SecondaryActions.shouldDirectStashForCollectedItems(emptyList(), imagePayload))
        assertFalse(SecondaryActions.shouldDirectStashForCollectedItems(emptyList(), textPayload))
    }

    @Test
    fun wechatWithPlainTextHasNoCapsule() {
        val parent = match(wechatRule, "hello")
        assertTrue(SecondaryActions.resolve(parent, textPayload, "https://example.com").isEmpty())
    }

    @Test
    fun wechatImageWithoutQrHasNoCapsule() {
        val parent = match(wechatRule)
        assertTrue(SecondaryActions.resolve(parent, imagePayload, null).isEmpty())
        assertTrue(SecondaryActions.resolve(parent, imagePayload, "   ").isEmpty())
    }

    @Test
    fun wechatUrlOrTextQrOffersOnlyWeChatScan() {
        val parent = match(wechatRule)
        for (qrContent in listOf("https://example.com/a?b=1&c=2", "hello world")) {
            val actions = SecondaryActions.resolve(parent, imagePayload, qrContent)
            assertEquals(listOf("qr_wechat"), actions.map { it.id })
            assertEquals("微信扫码", actions[0].label)
            assertEquals("action://wechat_scan", actions[0].match.rule.schemeTemplate)
            assertEquals(qrContent, actions[0].copyBeforeLaunch)
        }
    }

    @Test
    fun wechatNativeQrUrlOffersOnlyWeChatOpen() {
        val parent = match(wechatRule)
        val actions = SecondaryActions.resolve(parent, imagePayload, "https://weixin.qq.com/r/abc123")
        assertEquals(listOf("qr_wechat"), actions.map { it.id })
        assertEquals("微信打开", actions[0].label)
        assertEquals("http://weixin.qq.com/r/abc123", actions[0].match.queryText)

        val schemeActions = SecondaryActions.resolve(parent, imagePayload, "weixin://dl/business/?t=1")
        assertEquals(listOf("qr_wechat"), schemeActions.map { it.id })
        assertEquals("微信打开", schemeActions[0].label)
        assertEquals("weixin://dl/business/?t=1", schemeActions[0].match.queryText)
    }

    @Test
    fun installedPackagesFilterWeChatQrAction() {
        val parent = match(wechatRule)
        assertTrue(
            SecondaryActions.resolve(
                parent,
                imagePayload,
                "https://example.com/qr",
                installedPackages = setOf("com.eg.android.AlipayGphone")
            ).isEmpty()
        )
        val available = SecondaryActions.resolve(
            parent,
            imagePayload,
            "https://example.com/qr",
            installedPackages = setOf("com.tencent.mm")
        )
        assertEquals(listOf("qr_wechat"), available.map { it.id })
    }

    @Test
    fun dialSlotOffersSaveContactAndCopyNumber() {
        val dialRule = rule("dial", IntentCategory.SOCIAL, pkg = "", scheme = "action://dial_phone")
        val parent = match(dialRule, "13800138000")
        val payload = PortalPayload(type = PayloadType.TEXT, text = "联系电话 13800138000")

        val actions = SecondaryActions.resolve(parent, payload, null)
        assertEquals(listOf("phone_save_contact", "phone_copy"), actions.map { it.id })
        assertEquals("存联系人", actions[0].label)
        assertEquals("action://save_contact", actions[0].match.rule.schemeTemplate)
        assertEquals("13800138000", actions[0].match.queryText)
        assertEquals("复制号码", actions[1].label)
        assertEquals("action://copy_text", actions[1].match.rule.schemeTemplate)
        assertEquals("13800138000", actions[1].match.queryText)
        assertTrue(SecondaryActions.supportsDwell(dialRule))
    }

    @Test
    fun stashRuleRecognizedAndNeverHasSecondaryCapsule() {
        val stashRule = rule("stash", IntentCategory.SOCIAL, pkg = "", scheme = SecondaryActions.SCHEME_STASH_TRANSFER)
        val copyRule = rule("copy", IntentCategory.SOCIAL, pkg = "", scheme = "action://copy_text")
        assertTrue(SecondaryActions.isStashRule(stashRule))
        assertFalse(SecondaryActions.isStashRule(copyRule))
        assertFalse(SecondaryActions.supportsDwell(stashRule))
        assertTrue(SecondaryActions.resolve(match(stashRule, "hello"), textPayload, null).isEmpty())
        assertTrue(SecondaryActions.resolve(match(stashRule, ""), imagePayload, "https://a.b").isEmpty())
    }

    @Test
    fun normalizeForegroundSharePackageMapsGoogleAppToGeminiWhenInstalled() {
        assertEquals(
            "com.google.android.apps.bard",
            HyperFreeformLauncher.normalizeForegroundSharePackage(
                "com.google.android.googlequicksearchbox",
                isGeminiInstalled = true
            )
        )
        assertEquals(
            "com.google.android.googlequicksearchbox",
            HyperFreeformLauncher.normalizeForegroundSharePackage(
                "com.google.android.googlequicksearchbox",
                isGeminiInstalled = false
            )
        )
        assertEquals(
            "com.tencent.mm",
            HyperFreeformLauncher.normalizeForegroundSharePackage(
                "com.tencent.mm",
                isGeminiInstalled = true
            )
        )
    }

    @Test
    fun douyinImageShareTargetsExposeBothSubActionsWithExplicitComponent() {
        val douyinRule = rule("douyin", IntentCategory.MEDIA, "com.ss.android.ugc.aweme", scheme = "snssdk1128://search/result?keyword={q}")
            .copy(supportsImage = true)
        val targets = listOf(
            ShareTargetScanner.ShareActivityTarget(
                packageName = "com.ss.android.ugc.aweme",
                activityName = "com.ss.android.ugc.aweme.share.OpenPlatformShareRealActivity",
                label = "发布到抖音",
                appName = "抖音",
                supportsText = false,
                supportsImage = true
            ),
            ShareTargetScanner.ShareActivityTarget(
                packageName = "com.ss.android.ugc.aweme",
                activityName = "com.ss.android.ugc.aweme.share.ui.SystemShareNewActivity",
                label = "分享给朋友",
                appName = "抖音",
                supportsText = false,
                supportsImage = true
            )
        )

        val actions = SecondaryActions.resolve(match(douyinRule), imagePayload, null, shareTargets = targets)
        assertEquals(listOf("发布到抖音", "分享给朋友"), actions.map { it.label })
        assertTrue(actions.all { it.preservePayloadType })
        assertTrue(actions.all { it.match.rule.schemeTemplate == "action://share" })
        assertEquals(
            listOf(
                "com.ss.android.ugc.aweme.share.OpenPlatformShareRealActivity",
                "com.ss.android.ugc.aweme.share.ui.SystemShareNewActivity"
            ),
            actions.map { it.match.rule.activityName }
        )
    }

    @Test
    fun wechatImageWithQrAndShareTargetsPlacesQrFirstAndCapsAtMax() {
        val manyTargets = (1..10).map { i ->
            ShareTargetScanner.ShareActivityTarget(
                packageName = "com.tencent.mm",
                activityName = "com.tencent.mm.ui.tools.Target$i",
                label = "入口$i",
                appName = "微信",
                supportsText = false,
                supportsImage = true
            )
        }

        val actions = SecondaryActions.resolve(
            parent = match(wechatRule),
            payload = imagePayload,
            qrText = "https://example.com/qr",
            installedPackages = setOf("com.tencent.mm"),
            shareTargets = manyTargets
        )
        assertEquals(SecondaryActions.MAX_SUB_ACTIONS, actions.size)
        assertEquals("qr_wechat", actions.first().id)
        assertFalse(actions.first().preservePayloadType)
        assertEquals("入口1", actions[1].label)
        assertTrue(actions[1].preservePayloadType)
    }

    @Test
    fun singleImageTargetIsHiddenWhileDistinctTextShareTargetIsExposed() {
        val appRule = rule("coolapk", IntentCategory.SEARCH, "com.coolapk.market", scheme = "coolmarket://search?q={q}")
            .copy(supportsImage = true)
        val singleImage = listOf(
            ShareTargetScanner.ShareActivityTarget(
                "com.coolapk.market",
                "com.coolapk.market.view.feedv8.ShareFeedV8Activity",
                "分享到酷安",
                "酷安",
                supportsText = true,
                supportsImage = true
            )
        )
        assertTrue(SecondaryActions.resolve(match(appRule), imagePayload, null, shareTargets = singleImage).isEmpty())

        val textActions = SecondaryActions.resolve(match(appRule, "hello"), textPayload, null, shareTargets = singleImage)
        assertEquals(listOf("分享到酷安"), textActions.map { it.label })
        assertTrue(textActions.first().preservePayloadType)

        val sameNameTarget = listOf(
            ShareTargetScanner.ShareActivityTarget(
                "com.autonavi.minimap",
                "com.autonavi.map.activity.NewMapActivity",
                "高德地图",
                "高德地图",
                supportsText = true,
                supportsImage = false
            )
        )
        val amapRule = rule("amap", IntentCategory.NAVIGATION, "com.autonavi.minimap").copy(name = "高德地图")
        assertTrue(SecondaryActions.resolve(match(amapRule, "地址"), textPayload, null, shareTargets = sameNameTarget).isEmpty())
    }

    @Test
    fun supportsDwellOverloadRespectsShareAppsAndExcludesPinnedSlots() {
        val douyinRule = rule("douyin", IntentCategory.MEDIA, "com.ss.android.ugc.aweme").copy(supportsImage = true)
        val galleryRule = rule("gallery", IntentCategory.SOCIAL, "com.miui.gallery", scheme = "action://save_gallery")
        val copyRule = rule("copy", IntentCategory.SOCIAL, "", scheme = "action://copy_text")

        val douyinApp = ShareTargetScanner.DiscoveredShareApp(
            packageName = "com.ss.android.ugc.aweme",
            appName = "抖音",
            ruleId = "share_com_ss_android_ugc_aweme",
            supportsText = false,
            supportsImage = true,
            textActivities = emptyList(),
            imageActivities = listOf(
                ShareTargetScanner.ShareActivityTarget("com.ss.android.ugc.aweme", ".A", "发布到抖音", "抖音", false, true),
                ShareTargetScanner.ShareActivityTarget("com.ss.android.ugc.aweme", ".B", "分享给朋友", "抖音", false, true)
            )
        )
        val byPkg = mapOf(douyinApp.packageName to douyinApp)

        assertTrue(SecondaryActions.supportsDwell(douyinRule, imagePayload, byPkg))
        assertFalse(SecondaryActions.supportsDwell(douyinRule, textPayload, byPkg))
        assertFalse(SecondaryActions.supportsDwell(galleryRule, imagePayload, byPkg))
        assertFalse(SecondaryActions.supportsDwell(copyRule, imagePayload, byPkg))
        assertFalse(SecondaryActions.supportsDwell(douyinRule, imagePayload, emptyMap()))
    }
}
