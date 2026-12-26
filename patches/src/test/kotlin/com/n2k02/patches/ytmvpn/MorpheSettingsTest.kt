package com.n2k02.patches.ytmvpn

import app.morphe.patcher.patch.readXml
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

/** Reads the declaration with the XML reader that Morphe uses for it. */
class MorpheSettingsTest {
    private fun screens(text: String) = readXml(text.byteInputStream()).use { xml ->
        assertEquals("morphe-add-on-preferences", xml.root.tag)
        xml.root.children.map { screen ->
            assertEquals("screen", screen.tag)
            val preference = screen.children.single()
            Triple(
                preference.attribute("android:key"),
                screen.attribute("key") ?: screen.attribute("after"),
                preference.children.singleOrNull()?.attribute("android:action")
            )
        }
    }

    private val entry = Triple(PREFERENCE_KEY, MORPHE_ADVANCED_KEY, SETTINGS_ACTION)

    @Test
    fun `adds the entry to the Miscellaneous group`() {
        assertEquals(listOf(entry), screens(declareMorpheEntry(null)))
    }

    @Test
    fun `shows an icon like the other entries`() {
        val preference = readXml(declareMorpheEntry(null).byteInputStream()).use { xml ->
            xml.root.children.single().children.single()
                .let { it.attribute("android:icon") to it.attribute("android:layout") }
        }
        assertEquals("@drawable/$ICON" to MORPHE_ICON_LAYOUT, preference)

        val icon = javaClass.classLoader.getResourceAsStream("ytmvpn-res/drawable/$ICON.xml")!!
        assertEquals("vector", icon.use(::readXml).use { it.root.tag })
    }

    @Test
    fun `keeps the entries of other add-ons`() {
        val other = """
            <morphe-add-on-preferences>
                <screen after="morphe_x"><Preference xmlns:android="http://schemas.android.com/apk/res/android" android:key="other" /></screen>
            </morphe-add-on-preferences>
        """.trimIndent()
        assertEquals(listOf(Triple("other", "morphe_x", null), entry), screens(declareMorpheEntry(other)))
    }

    @Test
    fun `does not damage an unknown file`() {
        assertFailsWith<IllegalArgumentException> { declareMorpheEntry("<other />") }
    }
}
