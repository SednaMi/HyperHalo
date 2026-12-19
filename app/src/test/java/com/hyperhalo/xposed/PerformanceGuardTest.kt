package com.hyperhalo.xposed

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PerformanceGuardTest {

    @Test
    fun `pre-extract stationary delay is within 180 to 200 ms`() {
        assertTrue(
            "PRE_EXTRACT_DELAY_MS=${ContentCaptureHook.PRE_EXTRACT_DELAY_MS} must be in 180..200",
            ContentCaptureHook.PRE_EXTRACT_DELAY_MS in 180L..200L
        )
    }

    @Test
    fun `extractPackageNameFromArg resolves supported shapes without calling toString`() {
        class GetterHolder {
            @Suppress("unused")
            fun getPackageName(): String = "io.github.sednami.hyperhalo"
        }

        class NameFieldHolder {
            @Suppress("unused")
            private val mName: String = "com.example.named"
        }

        class InnerPkg {
            @Suppress("unused")
            fun getPackageName(): String = "com.example.inner"
        }

        class PkgFieldHolder {
            @Suppress("unused")
            private val pkg: InnerPkg = InnerPkg()
        }

        class ExplodingToString {
            override fun toString(): String {
                throw AssertionError("toString() must not be called in hot AppsFilter path")
            }
        }

        assertEquals("io.github.sednami.hyperhalo", SystemServerHook.extractPackageNameFromArg("io.github.sednami.hyperhalo"))
        assertEquals("io.github.sednami.hyperhalo", SystemServerHook.extractPackageNameFromArg(GetterHolder()))
        assertEquals("com.example.named", SystemServerHook.extractPackageNameFromArg(NameFieldHolder()))
        assertEquals("com.example.inner", SystemServerHook.extractPackageNameFromArg(PkgFieldHolder()))
        assertNull(SystemServerHook.extractPackageNameFromArg(ExplodingToString()))
        assertNull(SystemServerHook.extractPackageNameFromArg(42))
        assertNull(SystemServerHook.extractPackageNameFromArg(null))
    }
}
