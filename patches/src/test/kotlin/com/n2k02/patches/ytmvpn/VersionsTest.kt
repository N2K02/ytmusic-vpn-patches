package com.n2k02.patches.ytmvpn

import app.morphe.patcher.patch.PatchException
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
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
    fun `explains why an old version does not work`() {
        requireProxySupport(emptyList())
        val message = assertFailsWith<PatchException> {
            requireProxySupport(listOf("setProxyOptions", "createHttpProxy"))
        }.message!!
        assertTrue("Use a newer version" in message, message)
        assertTrue("setProxyOptions, createHttpProxy" in message, message)
    }

    @Test
    fun `lists every known version once`() {
        val versions = YOUTUBE_MUSIC.targets.map { it.version }
        assertEquals(versions.distinct(), versions)
    }
}
