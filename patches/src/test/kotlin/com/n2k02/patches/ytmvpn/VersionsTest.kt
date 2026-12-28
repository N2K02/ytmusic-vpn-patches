package com.n2k02.patches.ytmvpn

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class VersionsTest {
    private fun targets(version: String) = YOUTUBE_MUSIC.targets.filter { it.supports(version) }

    @Test
    fun `accepts any version`() {
        for (version in listOf("8.10.52", "9.20.51", "9.51.51", "10.01.50", "11.0.0")) {
            assertTrue(targets(version).isNotEmpty(), version)
        }
    }

    @Test
    fun `versions that were not tried are experimental`() {
        assertTrue(targets("10.01.50").all { it.isExperimental })
        assertTrue(targets("9.35.54").any { !it.isExperimental })
    }

    @Test
    fun `does not skip a version with proxy support`() {
        assertNull(skipReason(emptyList()))
    }

    @Test
    fun `warns why an old version is skipped`() {
        val message = skipReason(listOf("setProxyOptions", "createHttpProxy"))!!
        assertTrue("Skipped" in message && "too old" in message, message)
        assertTrue("setProxyOptions, createHttpProxy" in message, message)
    }

    @Test
    fun `lists every known version once`() {
        val versions = YOUTUBE_MUSIC.targets.map { it.version }
        assertEquals(versions.distinct(), versions)
    }
}
