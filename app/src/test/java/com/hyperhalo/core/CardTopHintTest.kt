package com.hyperhalo.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class CardTopHintTest {

    @Test
    fun resolveSync_prioritizesCodeOverConversion() {
        val mixed = "【菜鸟】取件码 3-1-2048，到付 $12.5"
        val hint = CardTopHintResolver.resolveSync(mixed)
        assertNotNull(hint)
        assertEquals(TopHintKind.OTP_OR_PICKUP_CODE, hint!!.kind)
        assertEquals("3-1-2048", hint.copyValue)
        assertTrue(hint.displayLine.contains("取件码"))
        assertTrue(hint.displayLine.contains("3-1-2048"))
        assertFalse(hint.displayLine.contains("复制"))
    }

    @Test
    fun resolveSync_returnsConversionWhenNoCode() {
        val hint = CardTopHintResolver.resolveSync("$19.99")
        assertNotNull(hint)
        assertEquals(TopHintKind.QUICK_CONVERSION, hint!!.kind)
        assertTrue(hint.displayLine.contains("¥"))
    }

    @Test
    fun arbitration_enforcesStrictSingleSlotPriority() {
        val code = CardTopHint(TopHintKind.OTP_OR_PICKUP_CODE, "验证码 123456", "123456", "ok")
        val conv = CardTopHint(TopHintKind.QUICK_CONVERSION, "≈ ¥72", "72", "ok")
        val trans = CardTopHintResolver.fromTranslation("你好世界")!!
        val numbered = CardTopHint(TopHintKind.NUMBERED_ITEMS, "①②③", "1", "ok")

        assertEquals(code, CardTopHintResolver.selectWinner(conv, code))
        assertEquals(code, CardTopHintResolver.selectWinner(code, conv))
        assertEquals(conv, CardTopHintResolver.selectWinner(trans, conv))
        assertEquals(trans, CardTopHintResolver.selectWinner(numbered, trans))

        assertFalse(CardTopHintResolver.canReplace(code, trans))
        assertFalse(CardTopHintResolver.canReplace(conv, trans))
        assertFalse(CardTopHintResolver.canReplace(trans, trans))
        assertTrue(CardTopHintResolver.canReplace(null, trans))
        assertTrue(CardTopHintResolver.canReplace(numbered, trans))
        assertTrue(CardTopHintResolver.canReplace(trans, conv))
        assertTrue(CardTopHintResolver.canReplace(conv, code))
    }

    @Test
    fun shouldAttemptTranslation_blocksWhenHigherPrioritySyncHintExists() {
        val otpHint = CardTopHintResolver.resolveSync("Your verification code is 123456")
        assertNotNull(otpHint)
        assertFalse(CardTopHintResolver.shouldAttemptTranslation(otpHint, "Your verification code is 123456"))

        val plainEn = "Good morning everyone"
        assertNull(CardTopHintResolver.resolveSync(plainEn))
        assertTrue(CardTopHintResolver.shouldAttemptTranslation(null, plainEn))
    }
}
