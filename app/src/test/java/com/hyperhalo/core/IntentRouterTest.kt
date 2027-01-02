package com.hyperhalo.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class IntentRouterTest {

    @Test
    fun matchLocal_excludesPinnedTextUtilitiesAndPinnedTextMatchesProvidesThemForTextOnly() {
        val textPayload = PortalPayload(type = PayloadType.TEXT, text = "帮我总结这段会议记录")
        val textMatches = IntentRouter.matchLocal(textPayload)
        assertTrue(textMatches.isNotEmpty())
        assertTrue(textMatches.none { it.rule.id == "bigbang" || it.rule.id == "copy" })
        assertTrue(textMatches.any { it.rule.id == "gemini" })
        assertTrue(textMatches.any { it.rule.id == "browser" })
        assertTrue(textMatches.none { it.rule.id == "gallery" })

        val pinnedText = IntentRouter.pinnedTextMatches(textPayload)
        assertEquals(listOf("bigbang", "copy"), pinnedText.map { it.rule.id })

        val imagePayload = PortalPayload(type = PayloadType.IMAGE, imagePath = "/tmp/sample.png")
        assertTrue(IntentRouter.pinnedTextMatches(imagePayload).isEmpty())
    }

    @Test
    fun matchLocal_prioritizesTaobaoOnTaobaoCode() {
        val matches = IntentRouter.matchLocal(
            PortalPayload(type = PayloadType.TEXT, text = "复制这段口令￥Ab12Cd34Ef￥打开")
        )
        assertTrue(matches.isNotEmpty())
        assertEquals("taobao", matches.first().rule.id)
    }

    @Test
    fun matchLocal_prioritizesJdOnJdLink() {
        val matches = IntentRouter.matchLocal(
            PortalPayload(type = PayloadType.TEXT, text = "https://3.cn/12345 京东口令")
        )
        assertTrue(matches.any { it.rule.id == "jd" && it.confidence >= 0.99f })
        assertEquals("jd", matches.first().rule.id)
    }

    @Test
    fun matchLocal_prioritizesBrowserOnGenericAndBareUrl() {
        val explicitMatches = IntentRouter.matchLocal(
            PortalPayload(type = PayloadType.TEXT, text = "看看这篇文章 https://example.com/post/1")
        )
        assertEquals("browser", explicitMatches.first().rule.id)

        val bareMatches = IntentRouter.matchLocal(
            PortalPayload(type = PayloadType.TEXT, text = "仓库地址 github.com/user/repo，欢迎 Star")
        )
        assertEquals("browser", bareMatches.first().rule.id)
    }

    @Test
    fun matchLocal_prioritizesNavigationOnAddressHint() {
        val matches = IntentRouter.matchLocal(
            PortalPayload(type = PayloadType.TEXT, text = "晚上在深圳市民中心见面")
        )
        val topIds = matches.take(3).map { it.rule.id }
        assertTrue("amap" in topIds || "baidumap" in topIds)
    }

    @Test
    fun matchLocal_respectsCustomOrderOverrideForTextAndImage() {
        val customOrder = listOf("wechat", "deepseek", "gemini", "gallery", "copy", "bigbang")

        val textMatches = IntentRouter.matchLocal(
            PortalPayload(type = PayloadType.TEXT, text = "帮我润色这段话"),
            customOrderOverride = customOrder
        )
        assertEquals("wechat", textMatches[0].rule.id)
        assertEquals("deepseek", textMatches[1].rule.id)
        assertEquals("gemini", textMatches[2].rule.id)

        val imageMatches = IntentRouter.matchLocal(
            PortalPayload(type = PayloadType.IMAGE, imagePath = "/tmp/sample.jpg"),
            customOrderOverride = customOrder
        )
        assertEquals("wechat", imageMatches[0].rule.id)
        assertEquals("deepseek", imageMatches[1].rule.id)
        assertEquals("gemini", imageMatches[2].rule.id)
        assertEquals("gallery", imageMatches[3].rule.id)
    }

    @Test
    fun matchLocal_smartIntentPinsAboveCustomOrder() {
        val customOrder = listOf("wechat", "notes", "qq", "bigbang", "copy")

        val urlMatches = IntentRouter.matchLocal(
            PortalPayload(type = PayloadType.TEXT, text = "地址 https://amap.com/x，快来看"),
            customOrderOverride = customOrder
        )
        assertEquals("browser", urlMatches.first().rule.id)

        val taobaoMatches = IntentRouter.matchLocal(
            PortalPayload(type = PayloadType.TEXT, text = "￥Ab12Cd34Ef￥"),
            customOrderOverride = customOrder
        )
        assertEquals("taobao", taobaoMatches.first().rule.id)

        val jdMatches = IntentRouter.matchLocal(
            PortalPayload(type = PayloadType.TEXT, text = "京东口令 3.cn/abc"),
            customOrderOverride = customOrder
        )
        assertEquals("jd", jdMatches.first().rule.id)

        val addressMatches = IntentRouter.matchLocal(
            PortalPayload(type = PayloadType.TEXT, text = "晚上在深圳湾万象城碰面"),
            customOrderOverride = customOrder
        )
        assertEquals("amap", addressMatches.first().rule.id)
    }

    @Test
    fun matchLocal_onlyInstalledFiltersOutMissingPackagesButKeepsAlwaysAvailable() {
        val installedSubset = setOf(
            "com.google.android.apps.bard",
            "com.autonavi.minimap"
        )
        val payload = PortalPayload(type = PayloadType.TEXT, text = "导航去坂田万科广场")
        val matches = IntentRouter.matchLocal(
            payload,
            installedPackages = installedSubset,
            onlyInstalled = true
        )
        assertFalse(matches.any { it.rule.id == "baidumap" })
        assertTrue(matches.any { it.rule.id == "amap" })
        assertTrue(matches.any { it.rule.id == "gemini" })
        assertTrue(matches.any { it.rule.id == "browser" })
        assertFalse(matches.any { it.rule.id == "bigbang" || it.rule.id == "copy" })

        val pinned = IntentRouter.pinnedTextMatches(payload)
        assertEquals(listOf("bigbang", "copy"), pinned.map { it.rule.id })
    }

    @Test
    fun buildTargetUri_encodesChineseQuerySafelyAndExtractsBrowserUrl() {
        val amap = IntentRouter.builtInRules.first { it.id == "amap" }
        val uri = IntentRouter.buildTargetUri(amap, "坂田 万科")
        assertTrue(uri.startsWith("androidamap://poi?sourceApplication=HyperHalo&keywords="))
        assertTrue(uri.contains("%20"))

        val browser = IntentRouter.builtInRules.first { it.id == "browser" }
        assertEquals(
            "https://amap.com/x",
            IntentRouter.buildTargetUri(browser, "地址 https://amap.com/x，快来看")
        )
        assertEquals(
            "https://github.com/user/repo",
            IntentRouter.buildTargetUri(browser, "看下 github.com/user/repo")
        )
    }

    @Test
    fun builtInRules_includeNeteaseCoolapkPiliplusDianpingRikkahubAndBuiltInActions() {
        val ids = IntentRouter.builtInRules.map { it.id }.toSet()
        assertTrue("bigbang" in ids)
        assertTrue("copy" in ids)
        assertTrue("netease" in ids)
        assertTrue("coolapk" in ids)
        assertTrue("piliplus" in ids)
        assertTrue("dianping" in ids)
        assertTrue("rikkahub" in ids)
        assertTrue("tim" in ids)
        assertTrue("calendar" in ids)
        assertEquals("", IntentRouter.builtInRules.first { it.id == "browser" }.packageName)
        assertEquals(
            setOf("bigbang", "copy", "browser", "gallery", "calendar"),
            IntentRouter.alwaysAvailableIds
        )

        val netease = IntentRouter.builtInRules.first { it.id == "netease" }
        assertEquals("orpheus://nm/search/result?keyword=%E6%99%B4%E5%A4%A9", IntentRouter.buildTargetUri(netease, "晴天"))

        val taobao = IntentRouter.builtInRules.first { it.id == "taobao" }
        assertEquals("https://s.m.taobao.com/h5?q=%E8%80%B3%E6%9C%BA", IntentRouter.buildTargetUri(taobao, "耳机"))
    }

    @Test
    fun matchLocal_prioritizesAmapOnMallMeetup() {
        val matches = IntentRouter.matchLocal(
            PortalPayload(type = PayloadType.TEXT, text = "晚上 7 点在深圳湾万象城 L2 碰面")
        )
        assertTrue(matches.take(3).any { it.rule.id == "amap" })
    }

    @Test
    fun matchLocal_prioritizesCalendarOnDateTimeScheduleText() {
        val matches = IntentRouter.matchLocal(
            PortalPayload(type = PayloadType.TEXT, text = "明天下午3点半牙科复诊")
        )
        assertEquals("calendar", matches.first().rule.id)
        assertEquals("创建日程", matches.first().reason)
    }

    @Test
    fun matchLocal_returnsAllInstalledMatchingAppsWithout16Cap() {
        val installedAll = IntentRouter.builtInRules.map { it.packageName }.filter { it.isNotBlank() }.toSet()
        val matches = IntentRouter.matchLocal(
            PortalPayload(type = PayloadType.TEXT, text = "晴天"),
            installedPackages = installedAll,
            onlyInstalled = true
        )
        assertTrue(matches.size > 16)
        assertTrue(matches.any { it.rule.id == "amap" })
        assertTrue(matches.any { it.rule.id == "taobao" })
        assertTrue(matches.any { it.rule.id == "jd" })
        assertTrue(matches.any { it.rule.id == "netease" })
    }

    @Test
    fun matchLocal_includesGalleryFirstForImageAndGifAndExcludesTextOnlyActions() {
        val imageMatches = IntentRouter.matchLocal(
            PortalPayload(type = PayloadType.IMAGE, imagePath = "/tmp/sample.png")
        )
        assertTrue(imageMatches.all { it.rule.supportsImage })
        assertEquals("gallery", imageMatches[0].rule.id)
        assertEquals("gemini", imageMatches[1].rule.id)
        assertEquals("wechat", imageMatches[2].rule.id)
        assertTrue(imageMatches.none { it.rule.id == "bigbang" || it.rule.id == "copy" })

        val gifMatches = IntentRouter.matchLocal(
            PortalPayload(type = PayloadType.GIF, imagePath = "/tmp/sample.gif")
        )
        assertEquals("gallery", gifMatches.first().rule.id)

        val textMatches = IntentRouter.matchLocal(
            PortalPayload(type = PayloadType.TEXT, text = "你好")
        )
        assertTrue(textMatches.none { it.rule.id == "gallery" })
    }

    @Test
    fun pinnedUtilityMatches_includesBigBangAndCopyForImagePayload() {
        val imagePayload = PortalPayload(type = PayloadType.IMAGE, imagePath = "/tmp/sample.png")
        val pinned = IntentRouter.pinnedUtilityMatches(imagePayload)
        assertEquals(listOf("bigbang", "copy"), pinned.map { it.rule.id })
    }

    @Test
    fun regexTargets_stayHiddenWhenUnmatchedAndAutoPinWithGroupExtraction() {
        val normalMatches = IntentRouter.matchLocal(
            PortalPayload(type = PayloadType.TEXT, text = "今天天气真不错")
        )
        assertTrue(normalMatches.none { it.rule.id == "regex_bilibili_bv" })
        assertTrue(normalMatches.none { it.rule.id == "regex_baidu_pan" || it.rule.id == "regex_express" })

        val bvMatches = IntentRouter.matchLocal(
            PortalPayload(type = PayloadType.TEXT, text = "推荐这个视频 BV1xx411c7mD 太强了")
        )
        assertEquals("regex_bilibili_bv", bvMatches.first().rule.id)
        val bvUri = IntentRouter.buildTargetUri(
            rule = bvMatches.first().rule,
            query = bvMatches.first().queryText,
            extractedGroups = bvMatches.first().extractedGroups
        )
        assertEquals("bilibili://video/BV1xx411c7mD", bvUri)

        // Express tracking: prefers installed express app, falls back to Alipay express query
        val sfPayload = PortalPayload(type = PayloadType.TEXT, text = "顺丰单号 SF1234567890123 已发出")
        val sfWithCainiao = IntentRouter.matchLocal(
            sfPayload,
            installedPackages = setOf("com.cainiao.wireless", "com.eg.android.AlipayGphone"),
            onlyInstalled = true
        )
        assertEquals("cainiao", sfWithCainiao.first().rule.id)
        assertEquals("SF1234567890123", sfWithCainiao.first().queryText)

        val sfFallbackAlipay = IntentRouter.matchLocal(
            sfPayload,
            installedPackages = setOf("com.eg.android.AlipayGphone"),
            onlyInstalled = true
        )
        assertEquals("alipay", sfFallbackAlipay.first().rule.id)
        assertEquals("SF1234567890123", sfFallbackAlipay.first().queryText)

        // Cloud drive link: prefers installed drive app, falls back to default browser
        val baiduPayload = PortalPayload(
            type = PayloadType.TEXT,
            text = "链接：https://pan.baidu.com/s/EXAMPLE-0000-FAKE\n提取码：0000"
        )
        val baiduWithApp = IntentRouter.matchLocal(
            baiduPayload,
            installedPackages = setOf("com.baidu.netdisk"),
            onlyInstalled = true
        )
        assertEquals("baidunetdisk", baiduWithApp.first().rule.id)

        val baiduNoApp = IntentRouter.matchLocal(
            baiduPayload,
            installedPackages = emptySet(),
            onlyInstalled = true
        )
        assertEquals("browser", baiduNoApp.first().rule.id)
    }

    @Test
    fun buildTargetUri_manualSelectionTakesPriorityOverEmbeddedUrl() {
        val browser = IntentRouter.builtInRules.first { it.id == "browser" }
        // Manual non-URL phrase with an incidental domain word should search, not hijack as URL
        val manualSearch = IntentRouter.buildTargetUri(
            rule = browser,
            query = "看看 github.com/foo 教程",
            manualSelection = true
        )
        assertTrue(manualSearch.startsWith("https://www.bing.com/search?q="))

        // Manual direct URL still opens directly
        val manualUrl = IntentRouter.buildTargetUri(
            rule = browser,
            query = "https://github.com/foo",
            manualSelection = true
        )
        assertEquals("https://github.com/foo", manualUrl)
    }

    @Test
    fun extractExpressNumber_recognizesExpandedPrefixesAndFormatsAndAvoidsFalsePositives() {
        val cainiaoOnly = setOf("com.cainiao.wireless")

        // PHK prefix (user-reported case)
        val phkStandalone = IntentRouter.matchLocal(
            PortalPayload(type = PayloadType.TEXT, text = "PHK0011541300526"),
            installedPackages = cainiaoOnly,
            onlyInstalled = true
        )
        assertEquals("cainiao", phkStandalone.first().rule.id)
        assertEquals("PHK0011541300526", phkStandalone.first().queryText)

        assertEquals("PHK0011541300526", IntentRouter.extractExpressNumber("您的快递 PHK0011541300526 已派送"))
        assertEquals("JDV001234567890", IntentRouter.extractExpressNumber("京东快递 jdv001234567890"))
        assertEquals("DPK123456789012", IntentRouter.extractExpressNumber("德邦 DPK123456789012"))
        assertEquals("EA123456789CN", IntentRouter.extractExpressNumber("国际邮政 EA123456789CN 已发出"))
        assertEquals("1Z999AA10123456784", IntentRouter.extractExpressNumber("UPS 1Z999AA10123456784"))
        assertEquals("78123456789012", IntentRouter.extractExpressNumber("单号 78123456789012"))
        assertEquals("773123456789012", IntentRouter.extractExpressNumber("773123456789012"))
        assertEquals("431234567890123", IntentRouter.extractExpressNumber("431234567890123"))
        assertEquals("123456789012", IntentRouter.extractExpressNumber("快递单号 123456789012"))

        // Negative cases: URLs, mobile numbers, generic IDs
        assertEquals(null, IntentRouter.extractExpressNumber("https://example.com/PHK0011541300526"))
        assertEquals(null, IntentRouter.extractExpressNumber("快递员电话 13800138000"))
        assertEquals(null, IntentRouter.extractExpressNumber("ID1234567890"))
    }

    @Test
    fun matchLocal_injectsDialAndSaveContactOnlyWhenPhoneDetected() {
        val phoneMatches = IntentRouter.matchLocal(
            PortalPayload(type = PayloadType.TEXT, text = "请联系 +86 138-0013-8000 确认收货"),
            onlyInstalled = true
        )
        assertEquals("dial", phoneMatches[0].rule.id)
        assertEquals("13800138000", phoneMatches[0].queryText)
        assertEquals("save_contact", phoneMatches[1].rule.id)
        assertEquals("13800138000", phoneMatches[1].queryText)

        val plainMatches = IntentRouter.matchLocal(
            PortalPayload(type = PayloadType.TEXT, text = "今天下午开会讨论产品规划")
        )
        assertTrue(plainMatches.none { it.rule.id == "dial" || it.rule.id == "save_contact" })
    }

    // ---- B02 / T08 regressions ----

    @Test
    fun extractExpressNumber_masksUrlsAndIgnoresTextBeyondBound() {
        assertEquals(null, IntentRouter.extractExpressNumber("快递 https://example.com/t?id=SF1234567890123"))
        val longText = "https://example.com/t?no=JT0000000000000 " + "x".repeat(5000) + " 快递单号 SF9999999999999"
        assertEquals(null, IntentRouter.extractExpressNumber(longText))
        val withUrl = "快递单号 SF1234567890123 详情 https://example.com/t?no=YT0000000000000 " + "y".repeat(5000)
        assertEquals("SF1234567890123", IntentRouter.extractExpressNumber(withUrl))
    }

    private fun <T> withDisabledRules(vararg ids: String, block: () -> T): T {
        val before = PortalPrefs.settings.value
        PortalPrefs.update { it.copy(disabledRuleIds = it.disabledRuleIds + ids.toSet()) }
        try {
            return block()
        } finally {
            PortalPrefs.update { before }
        }
    }

    @Test
    fun matchLocal_disabledCloudDriveRuleIsNotResurrectedByDynamicCandidate() {
        val installed = setOf("com.quark.browser", "com.baidu.netdisk", "com.alicloud.databox")
        val quarkUrl = PortalPayload(type = PayloadType.TEXT, text = "https://pan.quark.cn/s/abcdef123456")
        val baiduUrl = PortalPayload(type = PayloadType.TEXT, text = "https://pan.baidu.com/s/1AbCdEfG")

        assertTrue(IntentRouter.matchLocal(quarkUrl, installedPackages = installed).any { it.rule.id == "quark" })
        assertTrue(IntentRouter.matchLocal(baiduUrl, installedPackages = installed).any { it.rule.id == "baidunetdisk" })

        withDisabledRules("quark", "baidunetdisk") {
            assertTrue(IntentRouter.matchLocal(quarkUrl, installedPackages = installed).none { it.rule.id == "quark" })
            assertTrue(IntentRouter.matchLocal(baiduUrl, installedPackages = installed).none { it.rule.id == "baidunetdisk" })
        }
    }

    @Test
    fun buildTargetUri_bareGroupTemplatesPickTheirOwnGroup() {
        val rule = RouteRule(
            id = "t", name = "t", packageName = "", category = IntentCategory.SEARCH,
            schemeTemplate = "{1}", matchRegex = """id=(\w+)""", extractGroup = 0
        )
        assertEquals(UrlExtractor.normalizeUrl("abc"), IntentRouter.buildTargetUri(rule, "id=abc"))
        val zero = rule.copy(schemeTemplate = "{0}")
        assertEquals(UrlExtractor.normalizeUrl("id=abc"), IntentRouter.buildTargetUri(zero, "id=abc"))
    }

    @Test
    fun buildTargetUri_templatePlaceholdersAreSinglePassAndEncoded() {
        val rule = RouteRule(
            id = "t", name = "t", packageName = "", category = IntentCategory.SEARCH,
            schemeTemplate = "app://x?a={1}&b={2}&q={match}", matchRegex = """(\S+) (\S+)""", extractGroup = 2
        )
        // Group 1 looks like a placeholder: it must stay literal (encoded), never re-expanded.
        assertEquals("app://x?a=%7B2%7D&b=real&q=real", IntentRouter.buildTargetUri(rule, "{2} real"))
        // Regex-replacement metacharacters in captured text must not break substitution.
        assertEquals("app://x?a=%241&b=%5C0&q=%5C0", IntentRouter.buildTargetUri(rule, "\$1 \\0"))
    }

    // ---- B08 / T30 regressions ----

    @Test
    fun matchBatch_mixedItemsPrioritizeMultimodalAppsAndPreserveGallery() {
        val mixedItems = listOf(
            StashItem(
                id = 1L,
                kind = StashItemKind.TEXT,
                text = "周末聚餐照片",
                imagePath = null,
                payloadType = PayloadType.TEXT,
                mimeType = "text/plain",
                sourcePackage = "com.tencent.mm",
                createdAtMs = 1_000L
            ),
            StashItem(
                id = 2L,
                kind = StashItemKind.IMAGE,
                text = "",
                imagePath = "/tmp/dinner.jpg",
                payloadType = PayloadType.IMAGE,
                mimeType = "image/jpeg",
                sourcePackage = "com.tencent.mm",
                createdAtMs = 2_000L
            )
        )
        val matches = IntentRouter.matchBatch(mixedItems)
        assertTrue(matches.isNotEmpty())
        val ids = matches.map { it.rule.id }
        // Gallery must remain available when batch contains an image
        assertTrue("gallery" in ids)
        // Multimodal apps (supporting both text and image) must rank ahead of text-only apps
        val firstNonMultimodalIdx = matches.indexOfFirst {
            !(it.rule.supportsText && it.rule.supportsImage) && it.rule.id != "gallery"
        }
        val wechatIdx = ids.indexOf("wechat")
        assertTrue(wechatIdx >= 0)
        if (firstNonMultimodalIdx >= 0) {
            assertTrue(wechatIdx < firstNonMultimodalIdx)
        }
    }

    @Test
    fun matchBatch_mixedItemsWithHighSignalUrlStillPinBrowserFirst() {
        val mixedItems = listOf(
            StashItem(
                id = 1L,
                kind = StashItemKind.TEXT,
                text = "参考链接 https://example.com/article",
                imagePath = null,
                payloadType = PayloadType.TEXT,
                mimeType = "text/plain",
                sourcePackage = "com.tencent.mm",
                createdAtMs = 1_000L
            ),
            StashItem(
                id = 2L,
                kind = StashItemKind.IMAGE,
                text = "",
                imagePath = "/tmp/cover.png",
                payloadType = PayloadType.IMAGE,
                mimeType = "image/png",
                sourcePackage = "com.tencent.mm",
                createdAtMs = 2_000L
            )
        )
        val matches = IntentRouter.matchBatch(mixedItems)
        assertTrue(matches.isNotEmpty())
        assertEquals("browser", matches.first().rule.id)
        assertTrue(matches.any { it.rule.id == "gallery" })
    }

    @Test
    fun portalPayload_mixedHelpersAndPinnedTextMatchesWorkForImageWithCaption() {
        val mixed = PortalPayload(
            type = PayloadType.IMAGE,
            text = "这是一张配图说明",
            imagePath = "/tmp/photo.jpg"
        )
        assertTrue(mixed.hasText)
        assertTrue(mixed.hasImage)
        assertTrue(mixed.isMixed)
        assertEquals(listOf("bigbang", "copy"), IntentRouter.pinnedTextMatches(mixed).map { it.rule.id })
        assertTrue(SecondaryActions.isImagePayload(mixed))
    }

    @Test
    fun allRulesAndMatchLocal_integrateDiscoveredShareAppsWithoutDuplicatingBuiltIns() {
        val discovered = listOf(
            ShareTargetScanner.DiscoveredShareApp(
                packageName = "com.discord",
                appName = "Discord",
                ruleId = "share_com_discord",
                supportsText = true,
                supportsImage = true,
                textActivities = emptyList(),
                imageActivities = emptyList()
            ),
            ShareTargetScanner.DiscoveredShareApp(
                packageName = "com.tencent.mm",
                appName = "微信",
                ruleId = "share_com_tencent_mm",
                supportsText = true,
                supportsImage = true,
                textActivities = emptyList(),
                imageActivities = emptyList()
            ),
            ShareTargetScanner.DiscoveredShareApp(
                packageName = "com.zhihu.android",
                appName = "知乎",
                ruleId = "share_com_zhihu_android",
                supportsText = true,
                supportsImage = true,
                textActivities = emptyList(),
                imageActivities = emptyList()
            )
        )

        val rules = IntentRouter.allRules(discovered)
        assertTrue(rules.any { it.id == "share_com_discord" })
        // Built-in WeChat is not duplicated
        assertEquals(1, rules.count { it.packageName == "com.tencent.mm" && it.kind == TargetKind.APP })
        // Built-in Zhihu gets upgraded to supportsImage = true when discovered share target supports images
        assertTrue(rules.first { it.id == "zhihu" }.supportsImage)
        // Douyin / Alipay / GitHub / TapTap built-in image support enabled
        assertTrue(rules.first { it.id == "douyin" }.supportsImage)
        assertTrue(rules.first { it.id == "alipay" }.supportsImage)
        assertTrue(rules.first { it.id == "github" }.supportsImage)
        assertTrue(rules.first { it.id == "taptap" }.supportsImage)

        val imageMatches = IntentRouter.matchLocal(
            payload = PortalPayload(type = PayloadType.IMAGE, imagePath = "/tmp/sample.jpg"),
            installedPackages = setOf("com.discord", "com.zhihu.android"),
            onlyInstalled = true,
            customOrderOverride = listOf("share_com_discord", "zhihu"),
            discoveredShareApps = discovered
        )
        assertEquals("share_com_discord", imageMatches.first().rule.id)
        assertEquals("zhihu", imageMatches[1].rule.id)

        withDisabledRules("share_com_discord") {
            val filtered = IntentRouter.matchLocal(
                payload = PortalPayload(type = PayloadType.IMAGE, imagePath = "/tmp/sample.jpg"),
                installedPackages = setOf("com.discord"),
                onlyInstalled = true,
                discoveredShareApps = discovered
            )
            assertTrue(filtered.none { it.rule.id == "share_com_discord" })
        }
    }

    @Test
    fun matchLocal_singlePassUrlMaskingPreservesPhoneExpressAndMiniProgramMatches() {
        val text = "顺丰SF1234567890123 联系13800138000 #小程序://测试助手/AbCdEf123456 https://wxaurl.cn/xyz789"
        val matches = IntentRouter.matchLocal(
            payload = PortalPayload(type = PayloadType.TEXT, text = text),
            installedPackages = setOf("com.tencent.mm", "com.sf.activity", "com.android.browser"),
            onlyInstalled = true
        )
        val ids = matches.map { it.rule.id }
        assertTrue("Expected dial rule for phone, got $ids", "dial" in ids)
        assertTrue("Expected browser rule for url, got $ids", "browser" in ids)
        assertTrue("Expected sf_express rule, got $ids", "sf_express" in ids)
        assertTrue("Expected wechat rule for mini-program, got $ids", "wechat" in ids)
    }

    @Test
    fun payloadTypeLink_keepsPinnedUtilitiesAndRoutesLikeText() {
        val linkPayload = PortalPayload(type = PayloadType.LINK, text = "https://youtu.be/dQw4w9WgXcQ")
        assertTrue(linkPayload.isTextLike)
        assertFalse(linkPayload.isMediaType)
        assertEquals(listOf("bigbang", "copy"), IntentRouter.pinnedUtilityMatches(linkPayload).map { it.rule.id })

        val matches = IntentRouter.matchLocal(linkPayload)
        assertEquals("browser", matches.first().rule.id)
        assertEquals("https://youtu.be/dQw4w9WgXcQ", UrlExtractor.extractFirstUrl("看看这个 youtu.be/dQw4w9WgXcQ"))
        assertEquals("https://bit.ly/3abcXYZ", UrlExtractor.extractFirstUrl("短链 bit.ly/3abcXYZ"))
    }

    @Test
    fun matchBatch_mixedMiniProgramAndImagePreservesWeChatTopPriority() {
        val installed = setOf("com.tencent.mm", "com.miui.notes", "com.google.android.apps.bard")
        val items = listOf(
            StashItem(
                id = 1L,
                kind = StashItemKind.TEXT,
                text = "#小程序://滴滴出行/30CaSJ3X8Lnz4Db",
                payloadType = PayloadType.TEXT
            ),
            StashItem(
                id = 2L,
                kind = StashItemKind.IMAGE,
                imagePath = "/tmp/pic.jpg",
                payloadType = PayloadType.IMAGE,
                mimeType = "image/jpeg"
            )
        )
        val matches = IntentRouter.matchBatch(items, installedPackages = installed, onlyInstalled = true)
        assertEquals("wechat", matches.first().rule.id)
        assertTrue(matches.any { it.rule.id == "gallery" })
    }

    @Test
    fun shareReceiveActivityHelpersResolveFallbackTextAndLinkType() {
        assertEquals(
            "主正文",
            com.hyperhalo.ui.ShareReceiveActivity.resolveSharedText("主正文", "标题", "剪贴板")
        )
        assertEquals(
            "剪贴板文本",
            com.hyperhalo.ui.ShareReceiveActivity.resolveSharedText("  ", "标题", "剪贴板文本")
        )
        assertEquals(
            "仅标题",
            com.hyperhalo.ui.ShareReceiveActivity.resolveSharedText(null, "仅标题", null)
        )
        assertEquals(
            PayloadType.LINK,
            com.hyperhalo.ui.ShareReceiveActivity.resolveTextPayloadType("https://github.com/SednaMi/HyperHalo")
        )
        assertEquals(
            PayloadType.TEXT,
            com.hyperhalo.ui.ShareReceiveActivity.resolveTextPayloadType("这是一段带链接的说明 https://github.com")
        )
    }
}
