package com.hyperhalo.overlay

/**
 * Lightweight 22dp monochrome wireframe icon categories for secondary share capsule items.
 */
enum class SubActionIconKind {
    CHAT,
    FILE,
    FAVORITE,
    FLASH_TRANSFER,
    MOMENTS,
    ALBUM,
    PUBLISH_VIDEO,
    QR_SCAN,
    CONTACT,
    COPY,
    SHARE_DEFAULT
}

/**
 * Pure presentation helpers for semantic wireframe icon selection and compact short-label
 * mapping inside [SecondaryCapsule]. Never mutates underlying RouteMatch launch targets.
 */
internal object SecondaryCapsulePresentation {

    private val whitespaceRegex = Regex("""\s+""")
    private val redundantPrefixes = listOf(
        "发送到", "分享到", "保存到", "添加到", "分享给", "上传到", "导入到", "发布到"
    )
    private val splitDelimiters = listOf("·", "：", ":", " - ", "—")

    fun resolveIconKind(
        rawLabel: String,
        activityName: String?,
        actionId: String
    ): SubActionIconKind {
        val label = rawLabel.trim()
        val actLower = activityName.orEmpty().substringAfterLast('.').lowercase()
        val idLower = actionId.lowercase()
        val combined = "$label $actLower $idLower"

        return when {
            idLower == "qr_wechat" ||
                "扫码" in label || "扫一扫" in label || "微信打开" in label || "qr" in idLower ->
                SubActionIconKind.QR_SCAN

            idLower == "phone_save_contact" || "联系人" in label || "save_contact" in idLower ->
                SubActionIconKind.CONTACT

            idLower == "phone_copy" || "复制" in label ->
                SubActionIconKind.COPY

            "朋友圈" in label || "说说" in label || "状态" in label || "动态" in label ||
                "timeline" in actLower || "qzonemood" in actLower || "sharetostatus" in actLower ->
                SubActionIconKind.MOMENTS

            "相册" in label || "贴图" in label || "图片" in label || "图库" in label ||
                "album" in actLower || "bizphoto" in actLower ->
                SubActionIconKind.ALBUM

            "快传" in label || "闪传" in label || "面对面" in label || "互传" in label ||
                "qlink" in actLower || "flashtransfer" in actLower ->
                SubActionIconKind.FLASH_TRANSFER

            "收藏" in label || "书签" in label ||
                "qfav" in actLower || "addfavorite" in actLower ->
                SubActionIconKind.FAVORITE

            "文件" in label || "助手" in label || "我的电脑" in label ||
                "qfile" in actLower ->
                SubActionIconKind.FILE

            "发布" in label || "抖音" in label || "视频" in label || "发帖" in label || "发微博" in label ||
                "composer" in actLower || "openplatformshare" in actLower ->
                SubActionIconKind.PUBLISH_VIDEO

            "好友" in label || "朋友" in label || "聊天" in label || "私信" in label ||
                "shareimgui" in actLower || actLower == "jumpactivity" || "systemsharenew" in actLower ->
                SubActionIconKind.CHAT

            "wechat" in combined && "share" in combined && "biz" !in actLower ->
                SubActionIconKind.CHAT

            else -> SubActionIconKind.SHARE_DEFAULT
        }
    }

    fun formatDisplayLabel(
        rawLabel: String,
        packageName: String,
        activityName: String?,
        isBanner: Boolean
    ): String {
        val cleaned = rawLabel.replace(whitespaceRegex, " ").trim()
        val actSimple = activityName.orEmpty().substringAfterLast('.')

        when (packageName) {
            "com.tencent.mm" -> {
                when {
                    actSimple.equals("ShareImgUI", ignoreCase = true) ||
                        "发送给朋友" in cleaned || "发送给好友" in cleaned ->
                        return if (isBanner) "发送给好友" else "好友"
                    actSimple.equals("ShareToTimeLineUI", ignoreCase = true) ||
                        "朋友圈" in cleaned -> return "朋友圈"
                    actSimple.equals("AddFavoriteUI", ignoreCase = true) ||
                        "收藏" in cleaned -> return "收藏"
                    actSimple.equals("ShareToStatusUI", ignoreCase = true) ||
                        "状态" in cleaned -> return "状态"
                    "贴图" in cleaned -> return "贴图"
                    actSimple.equals("ShareToBizPhotoAccountUI", ignoreCase = true) ||
                        "公众号" in cleaned -> return "公众号"
                }
            }

            "com.tencent.mobileqq", "com.tencent.tim" -> {
                when {
                    actSimple.equals("JumpActivity", ignoreCase = true) ||
                        "发送给好友" in cleaned ->
                        return if (isBanner) "发送给好友" else "好友"
                    actSimple.equals("qfileJumpActivity", ignoreCase = true) ||
                        "文件助手" in cleaned || "我的电脑" in cleaned -> return "文件助手"
                    actSimple.equals("QfavJumpActivity", ignoreCase = true) ||
                        "收藏" in cleaned -> return "收藏"
                    actSimple.equals("QlinkShareJumpActivity", ignoreCase = true) ||
                        "面对面" in cleaned -> return "面对面"
                    actSimple.equals("QQFlashTransferJumpActivity", ignoreCase = true) ||
                        "闪传" in cleaned -> return "QQ闪传"
                    actSimple.equals("QzoneMoodShareJumpActivity", ignoreCase = true) ||
                        "说说" in cleaned -> return "空间说说"
                    actSimple.equals("QzoneAlbumUploadJumpActivity", ignoreCase = true) ||
                        "相册" in cleaned -> return "空间相册"
                }
            }

            "com.ss.android.ugc.aweme", "com.ss.android.ugc.aweme.lite" -> {
                when {
                    actSimple.equals("OpenPlatformShareRealActivity", ignoreCase = true) ||
                        "发布到抖音" in cleaned -> return "发抖音"
                    actSimple.equals("SystemShareNewActivity", ignoreCase = true) ||
                        "分享给朋友" in cleaned -> return "给朋友"
                }
            }
        }

        if (cleaned.isBlank()) return "分享"

        var candidate = cleaned
        for (prefix in redundantPrefixes) {
            if (candidate.startsWith(prefix)) {
                val remainder = candidate.removePrefix(prefix).trim()
                if (remainder.length >= 2) {
                    candidate = remainder
                    break
                }
            }
        }

        if (!isBanner) {
            for (delim in splitDelimiters) {
                val idx = candidate.indexOf(delim)
                if (idx >= 2) {
                    candidate = candidate.substring(0, idx).trim()
                    break
                }
            }
        }

        return candidate.ifBlank { "分享" }
    }
}
