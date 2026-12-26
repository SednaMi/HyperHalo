package com.hyperhalo.xposed

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class GestureBarTakeoverTest {

    private val voicePkg = "com.miui.voiceassist"
    private val voiceCls = "com.xiaomi.voiceassistant.VoiceService"

    @Test
    fun `matches NavLongPress triggerType`() {
        assertTrue(
            SystemServerHook.isGestureBarLongPressVoiceIntent(
                action = "com.xiaomi.voiceassistant.action.START_VOICE",
                componentPkg = voicePkg,
                componentClass = voiceCls,
                triggerType = "NavLongPress",
                startFromKey = null
            )
        )
        assertTrue(
            SystemServerHook.isGestureBarLongPressVoiceIntent(
                action = null,
                componentPkg = voicePkg,
                componentClass = voiceCls,
                triggerType = "navlongpress",
                startFromKey = ""
            )
        )
    }

    @Test
    fun `matches fullscreen gesture line long press keys`() {
        assertTrue(
            SystemServerHook.isGestureBarLongPressVoiceIntent(
                action = null,
                componentPkg = voicePkg,
                componentClass = voiceCls,
                triggerType = null,
                startFromKey = "long_press_fullscreen_gesture_line"
            )
        )
        assertTrue(
            SystemServerHook.isGestureBarLongPressVoiceIntent(
                action = null,
                componentPkg = voicePkg,
                componentClass = voiceCls,
                triggerType = null,
                startFromKey = "long_press_full_screen_gesture_line"
            )
        )
    }

    @Test
    fun `rejects double click, power key, and mi ai key`() {
        assertFalse(
            SystemServerHook.isGestureBarLongPressVoiceIntent(
                action = null,
                componentPkg = voicePkg,
                componentClass = voiceCls,
                triggerType = "NavLongPress",
                startFromKey = "double_click_fullscreen_gesture_line"
            )
        )
        assertFalse(
            SystemServerHook.isGestureBarLongPressVoiceIntent(
                action = null,
                componentPkg = voicePkg,
                componentClass = voiceCls,
                triggerType = null,
                startFromKey = "long_press_power_key"
            )
        )
        assertFalse(
            SystemServerHook.isGestureBarLongPressVoiceIntent(
                action = null,
                componentPkg = voicePkg,
                componentClass = voiceCls,
                triggerType = null,
                startFromKey = "click_mi_ai_key"
            )
        )
    }

    @Test
    fun `rejects other packages, services, and missing extras`() {
        assertFalse(
            SystemServerHook.isGestureBarLongPressVoiceIntent(
                action = null,
                componentPkg = "com.example.other",
                componentClass = voiceCls,
                triggerType = "NavLongPress",
                startFromKey = "long_press_fullscreen_gesture_line"
            )
        )
        assertFalse(
            SystemServerHook.isGestureBarLongPressVoiceIntent(
                action = null,
                componentPkg = voicePkg,
                componentClass = "com.xiaomi.voiceassistant.OtherService",
                triggerType = "NavLongPress",
                startFromKey = null
            )
        )
        assertFalse(
            SystemServerHook.isGestureBarLongPressVoiceIntent(
                action = null,
                componentPkg = voicePkg,
                componentClass = voiceCls,
                triggerType = null,
                startFromKey = null
            )
        )
    }
}
