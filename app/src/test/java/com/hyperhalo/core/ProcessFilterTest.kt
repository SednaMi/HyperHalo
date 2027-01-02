package com.hyperhalo.core

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ProcessFilterTest {

    @Test
    fun allowsMainAppProcessAndBlocksChildProcesses() {
        assertTrue(ProcessFilter.shouldHookProcess("com.ss.android.ugc.aweme", "com.ss.android.ugc.aweme"))
        assertFalse(ProcessFilter.shouldHookProcess("com.ss.android.ugc.aweme", "com.ss.android.ugc.aweme:push"))
        assertFalse(ProcessFilter.shouldHookProcess("com.ss.android.ugc.aweme", "com.ss.android.ugc.aweme:miniapp0"))
        assertFalse(ProcessFilter.shouldHookProcess("com.ss.android.ugc.aweme", "com.ss.android.ugc.aweme:sandboxed_process0"))
        assertFalse(ProcessFilter.shouldHookProcess("com.tencent.mm", "com.tencent.mm:appbrand0"))
        assertFalse(ProcessFilter.shouldHookProcess("com.tencent.mm", "com.tencent.mm:tools"))
    }

    @Test
    fun allowsTaplusAndSystemServerWhileBlockingUnrelatedProcesses() {
        assertTrue(ProcessFilter.shouldHookProcess("com.miui.contentextension", "com.miui.contentextension"))
        assertTrue(ProcessFilter.shouldHookProcess("com.miui.contentextension", "com.miui.contentextension:service"))
        assertTrue(ProcessFilter.shouldHookProcess("android", "system_server"))
        assertFalse(ProcessFilter.shouldHookProcess("com.example.app", "com.other.unrelated"))
        assertFalse(ProcessFilter.shouldHookProcess("com.xiaomi.xmsf", "com.xiaomi.xmsf"))
        assertFalse(ProcessFilter.shouldHookProcess("com.google.android.gms", "com.google.android.gms"))
        assertFalse(ProcessFilter.shouldHookProcess("io.github.sednami.hyperhalo", "io.github.sednami.hyperhalo"))
        assertFalse(ProcessFilter.shouldHookProcess("com.hyperhalo", "com.hyperhalo"))
    }

    @Test
    fun zeroHookPackages_blockAllQqProcessesWhileAllowingTimMainProcess() {
        assertFalse(ProcessFilter.shouldHookProcess("com.tencent.mobileqq", "com.tencent.mobileqq"))
        assertFalse(ProcessFilter.shouldHookProcess("com.tencent.mobileqq", "com.tencent.mobileqq:msf"))
        assertFalse(ProcessFilter.shouldHookProcess("com.tencent.mobileqq", "com.tencent.mobileqq:qsec"))
        assertFalse(ProcessFilter.shouldHookProcess("com.tencent.mobileqq", "com.tencent.mobileqq:tool"))
        assertFalse(ProcessFilter.shouldHookProcess("com.tencent.mobileqq", null))
        assertFalse(ProcessFilter.shouldHookProcess("com.tencent.mobileqq", ""))
        assertTrue(ProcessFilter.shouldHookProcess("com.tencent.tim", "com.tencent.tim"))
        assertFalse(ProcessFilter.shouldHookProcess("com.tencent.tim", "com.tencent.tim:msf"))
        assertTrue(ProcessFilter.shouldHookProcess("com.tencent.tim", null))
        assertTrue(ProcessFilter.shouldHookProcess("com.tencent.tim", ""))
    }

    @Test
    fun allowsSecurityCenterMainAndUiProcessOnly() {
        assertTrue(ProcessFilter.shouldHookProcess("com.miui.securitycenter", "com.miui.securitycenter"))
        assertTrue(ProcessFilter.shouldHookProcess("com.miui.securitycenter", "com.miui.securitycenter:ui"))
        assertFalse(ProcessFilter.shouldHookProcess("com.miui.securitycenter", "com.miui.securitycenter.remote"))
        assertFalse(ProcessFilter.shouldHookProcess("com.miui.securitycenter", "com.miui.securitycenter.power"))
        assertFalse(ProcessFilter.shouldHookProcess("com.miui.securitycenter", "com.miui.securitycenter:other"))
    }
}
