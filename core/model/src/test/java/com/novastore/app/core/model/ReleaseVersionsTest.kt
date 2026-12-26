package com.novastore.app.core.model

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class ReleaseVersionsTest {

    @Test
    fun `tag decorations are ignored`() {
        assertEquals("1.4.2", ReleaseVersions.core("release-v1.4.2-beta"))
        assertEquals("2026.12.0", ReleaseVersions.core("2026.12.0"))
        assertNull(ReleaseVersions.core("nightly"))
    }

    @Test
    fun `newer release is detected`() {
        assertEquals(true, ReleaseVersions.isNewer("1.9.23", "v1.9.24"))
        assertEquals(true, ReleaseVersions.isNewer("1.9", "1.10"))
        assertEquals(true, ReleaseVersions.isNewer("2026.11.1-fdroid", "2026.12.0"))
    }

    @Test
    fun `same or older release is not an update`() {
        assertEquals(false, ReleaseVersions.isNewer("1.9.23", "v1.9.23"))
        assertEquals(false, ReleaseVersions.isNewer("1.9.23 (148)", "1.9.23"))
        assertEquals(false, ReleaseVersions.isNewer("2.0", "1.9.99"))
    }

    @Test
    fun `names without numbers cannot be compared`() {
        assertNull(ReleaseVersions.isNewer("latest", "1.0"))
        assertNull(ReleaseVersions.isNewer("1.0", "nightly"))
    }
}
