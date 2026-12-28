package com.n2k02.patches.ytmvpn

import app.morphe.patcher.patch.ApkFileType
import app.morphe.patcher.patch.AppTarget
import app.morphe.patcher.patch.Compatibility

internal val YOUTUBE_MUSIC = Compatibility(
    name = "YouTube Music",
    packageName = "com.google.android.apps.youtube.music",
    apkFileType = ApkFileType.APK_REQUIRED,
    appIconColor = 0xFF0000,
    targets = listOf(
        // The same versions as the Morphe patches, since both are applied together.
        AppTarget(version = "9.51.51", minSdk = 28, isExperimental = true),
        AppTarget(version = "9.50.51", minSdk = 28, isExperimental = true),
        AppTarget(version = "9.44.56", minSdk = 26, isExperimental = true),
        AppTarget(version = "9.35.54", minSdk = 26),
        AppTarget(version = "9.15.51", minSdk = 26),
        // Any other version. The patch only uses the public API of the network library, which is not
        // renamed between versions, and checks for it while patching.
        AppTarget(version = null, minSdk = 26, isExperimental = true),
    )
)

/**
 * @param missing What the network library of the app does not have.
 * @return Why the patch is skipped, or null if the app is supported.
 */
internal fun skipReason(missing: List<String>): String? {
    if (missing.isEmpty()) return null
    return "Skipped \"Built-in VPN\": this version of YouTube Music is too old, its network library has no " +
        "proxy support (missing: ${missing.joinToString()}). Use a newer version to get the VPN."
}
