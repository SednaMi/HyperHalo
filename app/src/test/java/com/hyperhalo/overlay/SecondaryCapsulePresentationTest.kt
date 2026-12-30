package com.hyperhalo.overlay

import org.junit.Assert.assertEquals
import org.junit.Test

class SecondaryCapsulePresentationTest {

    @Test
    fun resolveIconKind_matchesSemanticKeywordsAndFallbacks() {
        assertEquals(
            SubActionIconKind.CHAT,
            SecondaryCapsulePresentation.resolveIconKind("发送给朋友", "com.tencent.mm.ui.tools.ShareImgUI", "s0")
        )
        assertEquals(
            SubActionIconKind.FILE,
            SecondaryCapsulePresentation.resolveIconKind("文件助手", "com.tencent.mobileqq.activity.qfileJumpActivity", "s1")
        )
        assertEquals(
            SubActionIconKind.FAVORITE,
            SecondaryCapsulePresentation.resolveIconKind("保存到QQ收藏", "cooperation.qqfav.widget.QfavJumpActivity", "s2")
        )
        assertEquals(
            SubActionIconKind.FLASH_TRANSFER,
            SecondaryCapsulePresentation.resolveIconKind("QQ闪传·大文件无损传", "com.tencent.mobileqq.flashtransfer.activity.QQFlashTransferJumpActivity", "s3")
        )
        assertEquals(
            SubActionIconKind.MOMENTS,
            SecondaryCapsulePresentation.resolveIconKind("发送到朋友圈", "com.tencent.mm.ui.tools.ShareToTimeLineUI", "s4")
        )
        assertEquals(
            SubActionIconKind.ALBUM,
            SecondaryCapsulePresentation.resolveIconKind("保存到空间相册", "com.qzone.reborn.systemshare.QzoneAlbumUploadJumpActivity", "s5")
        )
        assertEquals(
            SubActionIconKind.PUBLISH_VIDEO,
            SecondaryCapsulePresentation.resolveIconKind("发布到抖音", "com.ss.android.ugc.aweme.share.OpenPlatformShareRealActivity", "s6")
        )
        assertEquals(
            SubActionIconKind.QR_SCAN,
            SecondaryCapsulePresentation.resolveIconKind("微信扫码", null, "qr_wechat")
        )
        assertEquals(
            SubActionIconKind.CONTACT,
            SecondaryCapsulePresentation.resolveIconKind("存联系人", null, "phone_save_contact")
        )
        assertEquals(
            SubActionIconKind.COPY,
            SecondaryCapsulePresentation.resolveIconKind("复制号码", null, "phone_copy")
        )
        assertEquals(
            SubActionIconKind.SHARE_DEFAULT,
            SecondaryCapsulePresentation.resolveIconKind("Notion", "notion.local.id.externalsharing.QuickCaptureActivity", "s7")
        )
    }

    @Test
    fun formatDisplayLabel_mapsWeChatQqDouyinAndStripsGenericPrefixes() {
        // WeChat
        assertEquals(
            "发送给好友",
            SecondaryCapsulePresentation.formatDisplayLabel("发送给朋友", "com.tencent.mm", "com.tencent.mm.ui.tools.ShareImgUI", isBanner = true)
        )
        assertEquals(
            "好友",
            SecondaryCapsulePresentation.formatDisplayLabel("发送给朋友", "com.tencent.mm", "com.tencent.mm.ui.tools.ShareImgUI", isBanner = false)
        )
        assertEquals(
            "朋友圈",
            SecondaryCapsulePresentation.formatDisplayLabel("发送到朋友圈", "com.tencent.mm", "com.tencent.mm.ui.tools.ShareToTimeLineUI", isBanner = false)
        )
        assertEquals(
            "收藏",
            SecondaryCapsulePresentation.formatDisplayLabel("添加到微信收藏", "com.tencent.mm", "com.tencent.mm.ui.tools.AddFavoriteUI", isBanner = false)
        )
        assertEquals(
            "状态",
            SecondaryCapsulePresentation.formatDisplayLabel("发送到微信状态", "com.tencent.mm", "com.tencent.mm.ui.tools.ShareToStatusUI", isBanner = false)
        )
        assertEquals(
            "贴图",
            SecondaryCapsulePresentation.formatDisplayLabel("分享为贴图", "com.tencent.mm", "com.tencent.mm.ui.tools.ShareToStickerUI", isBanner = false)
        )

        // QQ
        assertEquals(
            "发送给好友",
            SecondaryCapsulePresentation.formatDisplayLabel("发送给好友", "com.tencent.mobileqq", "com.tencent.mobileqq.activity.JumpActivity", isBanner = true)
        )
        assertEquals(
            "文件助手",
            SecondaryCapsulePresentation.formatDisplayLabel("文件助手", "com.tencent.mobileqq", "com.tencent.mobileqq.activity.qfileJumpActivity", isBanner = false)
        )
        assertEquals(
            "收藏",
            SecondaryCapsulePresentation.formatDisplayLabel("保存到QQ收藏", "com.tencent.mobileqq", "cooperation.qqfav.widget.QfavJumpActivity", isBanner = false)
        )
        assertEquals(
            "面对面",
            SecondaryCapsulePresentation.formatDisplayLabel("面对面快传", "com.tencent.mobileqq", "cooperation.qlink.QlinkShareJumpActivity", isBanner = false)
        )
        assertEquals(
            "QQ闪传",
            SecondaryCapsulePresentation.formatDisplayLabel("QQ闪传·大文件无损传", "com.tencent.mobileqq", "com.tencent.mobileqq.flashtransfer.activity.QQFlashTransferJumpActivity", isBanner = false)
        )
        assertEquals(
            "空间说说",
            SecondaryCapsulePresentation.formatDisplayLabel("分享到空间说说", "com.tencent.mobileqq", "com.qzone.reborn.systemshare.QzoneMoodShareJumpActivity", isBanner = false)
        )
        assertEquals(
            "空间相册",
            SecondaryCapsulePresentation.formatDisplayLabel("保存到空间相册", "com.tencent.mobileqq", "com.qzone.reborn.systemshare.QzoneAlbumUploadJumpActivity", isBanner = false)
        )

        // Douyin
        assertEquals(
            "发抖音",
            SecondaryCapsulePresentation.formatDisplayLabel("发布到抖音", "com.ss.android.ugc.aweme", "com.ss.android.ugc.aweme.share.OpenPlatformShareRealActivity", isBanner = false)
        )
        assertEquals(
            "给朋友",
            SecondaryCapsulePresentation.formatDisplayLabel("分享给朋友", "com.ss.android.ugc.aweme", "com.ss.android.ugc.aweme.share.ui.SystemShareNewActivity", isBanner = false)
        )

        // Third-party generic fallback
        assertEquals(
            "酷安",
            SecondaryCapsulePresentation.formatDisplayLabel("分享到酷安", "com.coolapk.market", ".ShareFeedV8Activity", isBanner = false)
        )
        assertEquals(
            "快传工具",
            SecondaryCapsulePresentation.formatDisplayLabel("发送到快传工具·高速传输", "com.example.tool", ".SendActivity", isBanner = false)
        )
        assertEquals(
            "分享",
            SecondaryCapsulePresentation.formatDisplayLabel("   ", "com.example.empty", null, isBanner = false)
        )
    }
}
