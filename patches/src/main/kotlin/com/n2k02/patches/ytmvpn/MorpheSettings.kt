package com.n2k02.patches.ytmvpn

/**
 * The file that the settings patch of Morphe reads the preferences of other patches from, and then
 * removes. It is not a resource, so without that patch it does nothing.
 */
internal const val ADD_ON_PREFERENCES_FILE = "morphe_addon_prefs.xml"
/** The last entry of the Miscellaneous group. If it is ever renamed, Morphe uses the main page instead. */
internal const val MORPHE_ADVANCED_KEY = "morphe_advanced_screen"
internal const val ICON = "n2k02_vpn"
/** The layout of the other entries with an icon. */
internal const val MORPHE_ICON_LAYOUT = "@layout/morphe_preference_with_icon"
private const val ADD_ON_ROOT_END = "</morphe-add-on-preferences>"

/**
 * Declares the VPN entry at the end of the Miscellaneous group of the Morphe settings.
 *
 * @param existing The declarations of other patches, which are kept, or null if there are none.
 */
internal fun declareMorpheEntry(existing: String?): String {
    val screen = """
        |    <screen after="$MORPHE_ADVANCED_KEY">
        |        <Preference xmlns:android="http://schemas.android.com/apk/res/android"
        |            android:key="$PREFERENCE_KEY"
        |            android:title="$PREFERENCE_TITLE"
        |            android:icon="@drawable/$ICON"
        |            android:layout="$MORPHE_ICON_LAYOUT">
        |            <intent android:action="$SETTINGS_ACTION" />
        |        </Preference>
        |    </screen>
        |""".trimMargin()

    if (existing == null) {
        return """<?xml version="1.0" encoding="utf-8"?>
            |<morphe-add-on-preferences xmlns:android="http://schemas.android.com/apk/res/android">
            |$screen$ADD_ON_ROOT_END
            |""".trimMargin()
    }
    val end = existing.lastIndexOf(ADD_ON_ROOT_END)
    require(end >= 0) { "Unknown content in $ADD_ON_PREFERENCES_FILE" }
    return existing.substring(0, end) + screen + existing.substring(end)
}
