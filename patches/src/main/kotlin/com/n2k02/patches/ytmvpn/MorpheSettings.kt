package com.n2k02.patches.ytmvpn

/**
 * The file that the settings patch of Morphe reads the preferences of other patches from, and then
 * removes. It is not a resource, so without that patch it does nothing.
 */
internal const val ADD_ON_PREFERENCES_FILE = "morphe_addon_prefs.xml"
private const val ADD_ON_ROOT_END = "</morphe-add-on-preferences>"

/**
 * Declares the VPN entry on the main page of the Morphe settings.
 *
 * @param existing The declarations of other patches, which are kept, or null if there are none.
 */
internal fun declareMorpheEntry(existing: String?): String {
    // No key or position, which adds it to the main page.
    val screen = """
        |    <screen>
        |        <Preference xmlns:android="http://schemas.android.com/apk/res/android"
        |            android:key="$PREFERENCE_KEY"
        |            android:title="$PREFERENCE_TITLE"
        |            android:summary="$PREFERENCE_SUMMARY">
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
