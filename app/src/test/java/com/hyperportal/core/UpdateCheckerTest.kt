package com.hyperportal.core

import org.junit.Assert.assertFalse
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
}
