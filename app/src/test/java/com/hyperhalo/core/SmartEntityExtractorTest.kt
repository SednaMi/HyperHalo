package com.hyperhalo.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

class SmartEntityExtractorTest {

    @Test
    fun extractCode_recognizesPickupCodesAndIgnoresDatesOrMobiles() {
        val cainiao = SmartEntityExtractor.extractCode("【菜鸟驿站】凭取件码 3-2-1048 到南门驿站领取包裹")
        assertNotNull(cainiao)
        assertEquals(SmartEntityExtractor.CodeKind.PICKUP_CODE, cainiao!!.kind)
        assertEquals("3-2-1048", cainiao.code)
        assertEquals("取件码", cainiao.displayLabel)

        val hivebox = SmartEntityExtractor.extractCode("【丰巢】您的包裹已存放，取件码【A12345】，请及时领取。")
        assertNotNull(hivebox)
        assertEquals("A12345", hivebox!!.code)

        val ping = SmartEntityExtractor.extractCode("包裹已到妈妈驿站，凭884210取件，如有疑问联系13800138000")
        assertNotNull(ping)
        assertEquals("884210", ping!!.code)

        val standalone = SmartEntityExtractor.extractCode("丰巢快递柜 2-1-803，日期 2026-12-20")
        assertNotNull(standalone)
        assertEquals("2-1-803", standalone!!.code)

        assertNull(SmartEntityExtractor.extractCode("丰巢快递柜通知 2026-12-20 联系 13800138000"))
    }

    @Test
    fun extractCode_recognizesChineseAndEnglishOtpCodes() {
        val zh = SmartEntityExtractor.extractCode("【某App】您的登录验证码是 482910，5分钟内有效，请勿泄露。")
        assertNotNull(zh)
        assertEquals(SmartEntityExtractor.CodeKind.VERIFICATION_CODE, zh!!.kind)
        assertEquals("482910", zh.code)
        assertEquals("验证码", zh.displayLabel)

        val before = SmartEntityExtractor.extractCode("654321 是您的动态验证码，请勿转发。")
        assertNotNull(before)
        assertEquals("654321", before!!.code)

        val en = SmartEntityExtractor.extractCode("Your verification code is 739104. Do not share it.")
        assertNotNull(en)
        assertEquals("739104", en!!.code)

        val enShort = SmartEntityExtractor.extractCode("Use OTP 9182 to sign in.")
        assertNotNull(enShort)
        assertEquals("9182", enShort!!.code)

        // Should NOT falsely match prices or durations
        assertNull(SmartEntityExtractor.extractCode("今天天气真不错，中午吃饭花了 45 元"))
        assertNull(SmartEntityExtractor.extractCode("验证码已过期，请 60 分钟后重试"))
    }

    @Test
    fun extractPhoneNumber_handlesMobileHotlineLandlineAndIntl() {
        assertEquals("13800138000", SmartEntityExtractor.extractPhoneNumber("联系电话：+86 138 0013 8000"))
        assertEquals("13912345678", SmartEntityExtractor.extractPhoneNumber("快递员手机 139-1234-5678"))
        assertEquals("4008208820", SmartEntityExtractor.extractPhoneNumber("客服热线 400-820-8820"))
        assertEquals("01088886666", SmartEntityExtractor.extractPhoneNumber("座机 010-88886666"))
        assertEquals("+14155550199", SmartEntityExtractor.extractPhoneNumber("US office +1 415-555-0199"))
        assertEquals("95588", SmartEntityExtractor.extractPhoneNumber("95588"))
        assertEquals("10086", SmartEntityExtractor.extractPhoneNumber("客服电话 10086"))

        // Short hotline without phone context or mixed with OTP should NOT trigger
        assertNull(SmartEntityExtractor.extractPhoneNumber("您的验证码是 95588"))
        assertNull(SmartEntityExtractor.extractPhoneNumber("今天日期是 2026-12-20"))
        // Emails, URLs, and express numbers must NOT trigger phone extraction
        assertNull(SmartEntityExtractor.extractPhoneNumber("联系邮箱 user13800138000@example.com"))
        assertNull(SmartEntityExtractor.extractPhoneNumber("https://example.com/13800138000"))
        assertNull(SmartEntityExtractor.extractPhoneNumber("顺丰单号 SF1234567890123"))
    }

    @Test
    fun extractCode_handlesLongWhitespaceWithoutBacktrackingAndKeepsBeforeKeywordMatch() {
        val padded = "123456" + " ".repeat(350) + "普通文本"
        val startNs = System.nanoTime()
        assertNull(SmartEntityExtractor.extractCode(padded))
        val elapsedMs = (System.nanoTime() - startNs) / 1_000_000L
        assert(elapsedMs < 500L) { "extractCode took too long on whitespace input: ${elapsedMs}ms" }

        val before = SmartEntityExtractor.extractCode("889900 是您的登录验证码，请勿泄露")
        assertNotNull(before)
        assertEquals("889900", before!!.code)
    }

    @Test
    fun extractCode_avoidsMonthDayPickupFalsePositiveAndOtpDurationFalsePositive() {
        val pickup = SmartEntityExtractor.extractCode("05-12 包裹到菜鸟驿站，凭 889900 取件")
        assertNotNull(pickup)
        assertEquals(SmartEntityExtractor.CodeKind.PICKUP_CODE, pickup!!.kind)
        assertEquals("889900", pickup.code)

        assertNull(SmartEntityExtractor.extractCode("菜鸟驿站通知 05-12 包裹已签收"))

        val otp = SmartEntityExtractor.extractCode("验证码有效期1000秒，码：654321")
        assertNotNull(otp)
        assertEquals(SmartEntityExtractor.CodeKind.VERIFICATION_CODE, otp!!.kind)
        assertEquals("654321", otp.code)
    }
}
