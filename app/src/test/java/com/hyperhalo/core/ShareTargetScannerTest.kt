package com.hyperhalo.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ShareTargetScannerTest {

    @Test
    fun aggregateRawEntries_mergesTextAndImageForSameComponent() {
        val snapshot = ShareTargetScanner.aggregateRawEntries(
            entries = listOf(
                ShareTargetScanner.RawShareEntry(
                    packageName = "com.example.chat",
                    activityName = "com.example.chat.ShareActivity",
                    label = "发给好友",
                    appName = "Chat",
                    supportsText = false,
                    supportsImage = true
                ),
                ShareTargetScanner.RawShareEntry(
                    packageName = "com.example.chat",
                    activityName = "com.example.chat.ShareActivity",
                    label = "",
                    appName = "Chat",
                    supportsText = true,
                    supportsImage = false
                )
            )
        )

        assertEquals(1, snapshot.apps.size)
        val app = snapshot.apps.first()
        assertTrue(app.supportsText)
        assertTrue(app.supportsImage)
        assertEquals(1, app.textActivities.size)
        assertEquals(1, app.imageActivities.size)
        assertEquals("发给好友", app.imageActivities.first().label)
        assertEquals("发给好友", app.textActivities.first().label)
    }

    @Test
    fun aggregateRawEntries_excludesSystemPlumbingAndSelfPackage() {
        val snapshot = ShareTargetScanner.aggregateRawEntries(
            entries = listOf(
                ShareTargetScanner.RawShareEntry("com.android.bluetooth", ".Opp", "BT", "BT", true, true),
                ShareTargetScanner.RawShareEntry("com.android.printspooler", ".Print", "Print", "Print", false, true),
                ShareTargetScanner.RawShareEntry("com.google.android.gms", ".Alias", "GMS", "GMS", false, true),
                ShareTargetScanner.RawShareEntry("io.github.sednami.hyperhalo", ".Self", "Self", "Self", true, true),
                ShareTargetScanner.RawShareEntry("com.discord", ".share.ShareActivity", "Discord", "Discord", true, true)
            ),
            selfPackage = "io.github.sednami.hyperhalo"
        )

        assertEquals(listOf("com.discord"), snapshot.apps.map { it.packageName })
    }

    @Test
    fun aggregateRawEntries_ordersPrimaryFirstAndDedupesDuplicateLabels() {
        val snapshot = ShareTargetScanner.aggregateRawEntries(
            entries = listOf(
                ShareTargetScanner.RawShareEntry(
                    "com.tencent.mm",
                    "com.tencent.mm.ui.tools.ShareToTimeLineUI",
                    "发送给朋友圈",
                    "微信",
                    supportsText = false,
                    supportsImage = true
                ),
                ShareTargetScanner.RawShareEntry(
                    "com.tencent.mm",
                    "com.tencent.mm.ui.tools.ShareImgUI",
                    "发送给朋友",
                    "微信",
                    supportsText = true,
                    supportsImage = true
                ),
                ShareTargetScanner.RawShareEntry(
                    "com.tencent.mm",
                    "com.tencent.mm.ui.tools.DuplicateShareImgUI",
                    " 发送给朋友 ",
                    "微信",
                    supportsText = false,
                    supportsImage = true
                ),
                ShareTargetScanner.RawShareEntry(
                    "com.tencent.mobileqq",
                    "cooperation.qzone.share.QzoneMoodShareJumpActivity",
                    "QQ空间",
                    "QQ",
                    supportsText = false,
                    supportsImage = true
                ),
                ShareTargetScanner.RawShareEntry(
                    "com.tencent.mobileqq",
                    "com.tencent.mobileqq.activity.JumpActivity",
                    "发送给好友",
                    "QQ",
                    supportsText = true,
                    supportsImage = true
                )
            )
        )

        val wechat = snapshot.activitiesByPackage.getValue("com.tencent.mm")
        assertEquals(
            listOf("com.tencent.mm.ui.tools.ShareImgUI", "com.tencent.mm.ui.tools.ShareToTimeLineUI"),
            wechat.imageActivities.map { it.activityName }
        )
        assertEquals(
            listOf("发送给朋友", "发送给朋友圈"),
            wechat.imageActivities.map { it.label }
        )

        val qq = snapshot.activitiesByPackage.getValue("com.tencent.mobileqq")
        assertEquals("com.tencent.mobileqq.activity.JumpActivity", qq.imageActivities.first().activityName)
        assertEquals(2, qq.imageActivities.size)
        assertTrue(qq.supportsText)
        assertFalse(qq.imageActivities.any { it.label.isBlank() })
    }

    @Test
    fun aggregateRawEntries_prioritizesPopularAppsAheadOfAlphabetical() {
        val snapshot = ShareTargetScanner.aggregateRawEntries(
            entries = listOf(
                ShareTargetScanner.RawShareEntry("com.aaa.unknown", ".Share", "AAA App", "AAA App", true, true),
                ShareTargetScanner.RawShareEntry("com.xiaomi.subscreencenter", ".pin.PinReceiveActivity", "贴背屏", "贴背屏", true, true),
                ShareTargetScanner.RawShareEntry("com.miui.voiceassist", ".ShareReceiverActivity", "问小爱", "小爱", true, true)
            )
        )

        assertEquals(
            listOf("com.miui.voiceassist", "com.xiaomi.subscreencenter", "com.aaa.unknown"),
            snapshot.apps.map { it.packageName }
        )
    }

    @Test
    fun buildShareRuleId_isStableAndBoundedTo64Chars() {
        val shortId = ShareTargetScanner.buildShareRuleId("com.miui.mishare.connectivity")
        assertEquals("share_com_miui_mishare_connectivity", shortId)

        val longPkg = "com.example.very.long.package.name.with.many.segments.for.share.testing.purposes"
        val longId1 = ShareTargetScanner.buildShareRuleId(longPkg)
        val longId2 = ShareTargetScanner.buildShareRuleId(longPkg)
        assertEquals(longId1, longId2)
        assertTrue(longId1.startsWith("share_"))
        assertTrue(longId1.length <= 64)
    }
}
