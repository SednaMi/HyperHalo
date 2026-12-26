package com.hyperhalo.core

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class UpdateCheckerTest {

    @Test
    fun `isNewerVersion detects semantic version upgrades`() {
        assertTrue(UpdateChecker.isNewerVersion("v0.3.0", "0.2.0"))
        assertTrue(UpdateChecker.isNewerVersion("0.2.1", "0.2.0"))
        assertTrue(UpdateChecker.isNewerVersion("v1.0.0", "0.9.9"))
        assertTrue(UpdateChecker.isNewerVersion("0.2.0.1", "0.2.0"))
    }

    @Test
    fun `isNewerVersion returns false for same or older versions`() {
        assertFalse(UpdateChecker.isNewerVersion("v0.2.0", "0.2.0"))
        assertFalse(UpdateChecker.isNewerVersion("0.2.0", "0.2.0"))
        assertFalse(UpdateChecker.isNewerVersion("v0.1.9", "0.2.0"))
        assertFalse(UpdateChecker.isNewerVersion("v0.2.0-beta", "0.2.0"))
    }

    @Test
    fun `extractTagFromReleaseRedirect parses valid github and relative urls`() {
        assertEquals(
            "v0.3.0",
            UpdateChecker.extractTagFromReleaseRedirect(
                "https://github.com/SednaMi/HyperHalo/releases/tag/v0.3.0"
            )
        )
        assertEquals(
            "v0.3.1",
            UpdateChecker.extractTagFromReleaseRedirect(
                "/SednaMi/HyperHalo/releases/tag/v0.3.1"
            )
        )
        assertEquals(
            "v0.3.2",
            UpdateChecker.extractTagFromReleaseRedirect(
                "https://github.com/SednaMi/HyperHalo/releases/tag/v0.3.2?ref=latest#notes"
            )
        )
        assertEquals(
            "v0.3.3+1",
            UpdateChecker.extractTagFromReleaseRedirect(
                "/SednaMi/HyperHalo/releases/tag/v0.3.3%2B1?foo=bar"
            )
        )
    }

    @Test
    fun `extractTagFromReleaseRedirect rejects invalid or non-github urls`() {
        assertNull(UpdateChecker.extractTagFromReleaseRedirect(null))
        assertNull(UpdateChecker.extractTagFromReleaseRedirect(""))
        assertNull(
            UpdateChecker.extractTagFromReleaseRedirect(
                "https://evil.com/SednaMi/HyperHalo/releases/tag/v0.3.0"
            )
        )
        assertNull(
            UpdateChecker.extractTagFromReleaseRedirect(
                "https://github.com/SednaMi/HyperHalo/releases/latest"
            )
        )
        assertNull(
            UpdateChecker.extractTagFromReleaseRedirect(
                "http://github.com/SednaMi/HyperHalo/releases/tag/v0.3.0"
            )
        )
        assertNull(
            UpdateChecker.extractTagFromReleaseRedirect(
                "//evil.com/SednaMi/HyperHalo/releases/tag/v0.3.0"
            )
        )
    }

    @Test
    fun `checkLatestReleaseWithFetchers falls back on 403 and 429`() = runBlocking {
        for (status in listOf(403, 429)) {
            var fallbackCalled = false
            val result = UpdateChecker.checkLatestReleaseWithFetchers(
                currentVersion = "0.2.0",
                fetchApiJson = { throw HttpStatusException(status) },
                fetchLatestRedirectLocation = {
                    fallbackCalled = true
                    "https://github.com/SednaMi/HyperHalo/releases/tag/v0.3.0"
                }
            )
            assertTrue("Expected fallback call for HTTP $status", fallbackCalled)
            assertTrue("Expected success for HTTP $status", result.isSuccess)
            val info = result.getOrThrow()
            assertEquals("0.2.0", info.currentVersion)
            assertEquals("0.3.0", info.latestVersion)
            assertTrue(info.hasUpdate)
            assertEquals("", info.releaseNotes)
            assertEquals(
                "${UpdateChecker.REPO_URL}/releases/tag/v0.3.0",
                info.releaseUrl
            )
            assertEquals(
                "${UpdateChecker.REPO_URL}/releases/tag/v0.3.0",
                info.downloadUrl
            )
        }
    }

    @Test
    fun `checkLatestReleaseWithFetchers does not fall back on 500`() = runBlocking {
        var fallbackCalled = false
        val result = UpdateChecker.checkLatestReleaseWithFetchers(
            currentVersion = "0.2.0",
            fetchApiJson = { throw HttpStatusException(500) },
            fetchLatestRedirectLocation = {
                fallbackCalled = true
                "https://github.com/SednaMi/HyperHalo/releases/tag/v0.3.0"
            }
        )
        assertFalse(fallbackCalled)
        assertTrue(result.isFailure)
        val err = result.exceptionOrNull()
        assertTrue(err is HttpStatusException)
        assertEquals(500, (err as HttpStatusException).code)
    }
}
