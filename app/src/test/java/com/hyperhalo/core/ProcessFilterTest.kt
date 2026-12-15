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
}
