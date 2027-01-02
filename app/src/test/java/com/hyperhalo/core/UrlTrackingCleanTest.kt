package com.hyperhalo.core

import org.junit.Assert.assertEquals
import org.junit.Test

class UrlTrackingCleanTest {

    @Test
    fun xiaohongshu_keepsXsecTokenAndStripsTrackingParams() {
        val dirty = "https://www.xiaohongshu.com/explore/66abc123?xsec_token=AB12CD_34&xhsshare=CopyLink&appuid=9999&apptime=1700000&xsec_source=app_share&share_from_user_hidden=true&author_share=1&type=normal&shareRedId=XYZ"
        assertEquals(
            "https://www.xiaohongshu.com/explore/66abc123?xsec_token=AB12CD_34",
            UrlExtractor.stripTrackingParams(dirty)
        )

        val shortDirty = "https://xhslink.com/a/abc123?xsec_token=KeepMe%3D1&xhsshare=WeixinSession&xsec_source=pc_share"
        assertEquals(
            "https://xhslink.com/a/abc123?xsec_token=KeepMe%3D1",
            UrlExtractor.stripTrackingParams(shortDirty)
        )
    }

    @Test
    fun wechatMp_keepsArticleIdentifiersAndStripsTrackingParams() {
        val dirty = "https://mp.weixin.qq.com/s?__biz=MzA5NTAw&mid=2650012345&idx=1&sn=deadbeef&chksm=cafe1234&scene=21&subscene=10000&clicktime=1710000&enterid=1710001&sessionid=svr_1&srcid=0101&poc_token=tok&wx_header=1#rd"
        assertEquals(
            "https://mp.weixin.qq.com/s?__biz=MzA5NTAw&mid=2650012345&idx=1&sn=deadbeef&chksm=cafe1234#rd",
            UrlExtractor.stripTrackingParams(dirty)
        )
    }

    @Test
    fun bilibili_keepsPlaybackParamsAndStripsTrackingParams() {
        val dirty = "https://www.bilibili.com/video/BV1xx411c7mD?p=2&t=123&vd_source=abcdef&spm_id_from=333.999&ts=170000&mid=12345&msource=main&from_source=web_search#reply"
        assertEquals(
            "https://www.bilibili.com/video/BV1xx411c7mD?p=2&t=123#reply",
            UrlExtractor.stripTrackingParams(dirty)
        )

        val mobileDirty = "https://m.bilibili.com/video/BV1xx411c7mD?bvid=BV1xx411c7mD&aid=170001&page=3&keyword=kotlin%20ui&share_medium=android&share_plat=android&share_source=COPY"
        assertEquals(
            "https://m.bilibili.com/video/BV1xx411c7mD?bvid=BV1xx411c7mD&aid=170001&page=3&keyword=kotlin%20ui",
            UrlExtractor.stripTrackingParams(mobileDirty)
        )
    }

    @Test
    fun taobaoAndJd_keepProductIdsAndStripTrackingParams() {
        val taobao = "https://item.taobao.com/item.htm?id=71234567890&spm=a21n57.1.0.0&ut_sk=1.abc&suid=def&bxsign=ghi&share_crt_v=1&un_site=0&sp_tk=xyz"
        assertEquals(
            "https://item.taobao.com/item.htm?id=71234567890",
            UrlExtractor.stripTrackingParams(taobao)
        )

        val jd = "https://item.jd.com/100012345678.html?skuId=100012345678&utm_source=kong&utm_medium=zssc&utm_campaign=t_1&gclid=abc"
        assertEquals(
            "https://item.jd.com/100012345678.html?skuId=100012345678",
            UrlExtractor.stripTrackingParams(jd)
        )

        val pdd = "https://mobile.yangkeduo.com/goods.html?goods_id=987654321&fbclid=fb123&_oc_refer_ad=keep"
        assertEquals(
            "https://mobile.yangkeduo.com/goods.html?goods_id=987654321&_oc_refer_ad=keep",
            UrlExtractor.stripTrackingParams(pdd)
        )
    }

    @Test
    fun youtubeSpotifyXTwitter_stripHostSpecificTrackingParamsAndRemoveEmptyQuery() {
        assertEquals(
            "https://youtu.be/dQw4w9WgXcQ",
            UrlExtractor.stripTrackingParams("https://youtu.be/dQw4w9WgXcQ?si=shareId123")
        )
        assertEquals(
            "https://www.youtube.com/watch?v=dQw4w9WgXcQ&t=42s",
            UrlExtractor.stripTrackingParams("https://www.youtube.com/watch?v=dQw4w9WgXcQ&si=abc&t=42s&feature=youtu.be&pp=ygU")
        )
        assertEquals(
            "https://open.spotify.com/track/4uLU6hMCjMI75M1A2tKUQC",
            UrlExtractor.stripTrackingParams("https://open.spotify.com/track/4uLU6hMCjMI75M1A2tKUQC?si=xyz123")
        )
        assertEquals(
            "https://x.com/google/status/1234567890",
            UrlExtractor.stripTrackingParams("https://x.com/google/status/1234567890?s=20&t=AbCdEf")
        )
        assertEquals(
            "https://twitter.com/google/status/1234567890#top",
            UrlExtractor.stripTrackingParams("https://twitter.com/google/status/1234567890?s=46&t=XyZ&ref_src=twsrc&ref_url=https%3A%2F%2Fa.com#top")
        )
    }

    @Test
    fun cleanTextUrls_preservesChineseProseAndOriginalEncoding() {
        val text = "快来看看这条笔记 https://www.xiaohongshu.com/explore/abc?xsec_token=TK1&xhsshare=CopyLink 真的超实用！还有视频 https://youtu.be/vid1?si=track&utm_source=wx。"
        val expected = "快来看看这条笔记 https://www.xiaohongshu.com/explore/abc?xsec_token=TK1 真的超实用！还有视频 https://youtu.be/vid1。"
        assertEquals(expected, UrlExtractor.cleanTextUrls(text))

        // Bare domain with tracking param stays bare (no unexpected scheme injected)
        val bareText = "帖子地址 x.com/dev/status/99?s=20&t=abc 不错"
        assertEquals("帖子地址 x.com/dev/status/99 不错", UrlExtractor.cleanTextUrls(bareText))

        // Clean bare domain stays unchanged
        val cleanText = "开源仓库 github.com/user/repo 欢迎 star"
        assertEquals(cleanText, UrlExtractor.cleanTextUrls(cleanText))
    }

    @Test
    fun normalizeAndExtract_automaticallyStripTrackingParams() {
        val text = "分享链接 https://example.com/article?page=2&UTM_SOURCE=mail&mc_eid=123#intro 结束"
        assertEquals(
            "https://example.com/article?page=2#intro",
            UrlExtractor.extractFirstUrl(text)
        )
        assertEquals(
            "https://example.com/article?q=hello%20world",
            UrlExtractor.normalizeUrl("example.com/article?q=hello%20world&fbclid=xyz&igshid=abc")
        )
    }

    @Test
    fun stripTrackingParams_malformedAndNonHttpInputsReturnedUnchanged() {
        val samples = listOf(
            "",
            "   ",
            "not a url at all",
            "://broken?utm_source=1",
            "http://?utm_source=1",
            "weixin://dl/business/?t=abc123&utm_source=x",
            "bilibili://video/BV1xx411c7mD?utm_source=x",
            "https://example.com/has space?utm_source=x"
        )
        for (s in samples) {
            assertEquals(s, UrlExtractor.stripTrackingParams(s))
        }
    }
}
