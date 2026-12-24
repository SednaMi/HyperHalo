package com.hyperhalo.core

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class TempMediaStoreUriTest {

    @Test
    fun matchesOnlyExternalImagesMediaRowUris() {
        assertTrue(isTempMediaStoreUri("content://media/external/images/media/12345"))
        assertTrue(isTempMediaStoreUri("content://media/external/images/media/1"))
        assertFalse(isTempMediaStoreUri("content://media/external/images/media/"))
        assertFalse(isTempMediaStoreUri("content://media/external/images/media/abc"))
        assertFalse(isTempMediaStoreUri("content://io.github.sednami.hyperhalo.fileprovider/portal_images/share_1.jpg"))
        assertFalse(isTempMediaStoreUri(null))
        assertFalse(isTempMediaStoreUri(""))
    }
}
