package com.hyperhalo.core

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PortalBridgeMediaMatchTest {

    @Test
    fun matchesMediaRequest_samePackageAndNearby_returnsTrue() {
        assertTrue(
            PortalBridgeProvider.matchesMediaRequest(
                entryPkg = "com.tencent.mm",
                entryX = 400f,
                entryY = 800f,
                reqPkg = "com.tencent.mm",
                reqX = 430f,
                reqY = 820f,
                maxDistPx = 192f,
                ageMs = 500L
            )
        )
    }

    @Test
    fun matchesMediaRequest_farAwayOrCrossPackage_returnsFalse() {
        assertFalse(
            PortalBridgeProvider.matchesMediaRequest(
                entryPkg = "com.tencent.mm",
                entryX = 100f,
                entryY = 200f,
                reqPkg = "com.tencent.mm",
                reqX = 500f,
                reqY = 600f,
                maxDistPx = 192f,
                ageMs = 400L
            )
        )
        assertFalse(
            PortalBridgeProvider.matchesMediaRequest(
                entryPkg = "com.tencent.mm",
                entryX = 400f,
                entryY = 800f,
                reqPkg = "com.xingin.xhs",
                reqX = 400f,
                reqY = 800f,
                maxDistPx = 192f,
                ageMs = 200L
            )
        )
    }

    @Test
    fun matchesMediaRequest_missingCoords_requiresFreshSamePackage() {
        assertTrue(
            PortalBridgeProvider.matchesMediaRequest(
                entryPkg = "com.tencent.mm",
                entryX = 400f,
                entryY = 800f,
                reqPkg = "com.tencent.mm",
                reqX = -1f,
                reqY = -1f,
                maxDistPx = 192f,
                ageMs = 900L
            )
        )
        assertFalse(
            PortalBridgeProvider.matchesMediaRequest(
                entryPkg = "com.tencent.mm",
                entryX = 400f,
                entryY = 800f,
                reqPkg = "com.tencent.mm",
                reqX = -1f,
                reqY = -1f,
                maxDistPx = 192f,
                ageMs = 1500L
            )
        )
        assertFalse(
            PortalBridgeProvider.matchesMediaRequest(
                entryPkg = "com.tencent.mm",
                entryX = 400f,
                entryY = 800f,
                reqPkg = "",
                reqX = -1f,
                reqY = -1f,
                maxDistPx = 192f,
                ageMs = 300L
            )
        )
    }
}
