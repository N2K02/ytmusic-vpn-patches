package com.n2k02.patches.ytmvpn

import app.morphe.patcher.extensions.InstructionExtensions.addInstruction
import app.morphe.patcher.patch.ApkFileType
import app.morphe.patcher.patch.AppTarget
import app.morphe.patcher.patch.Compatibility
import app.morphe.patcher.patch.PatchException
import app.morphe.patcher.patch.listApkEntries
import app.morphe.patcher.patch.patch
import app.morphe.patcher.patch.resourceFile
import app.morphe.patcher.patch.resourceXml

private const val EXTENSION_CLASS = "Lcom/n2k02/ytmvpn/VpnPatch;"
private const val SETTINGS_ACTIVITY = "com.n2k02.ytmvpn.VpnSettingsActivity"
private const val LOGIN_ACTIVITY = "com.n2k02.ytmvpn.ProtonLoginActivity"
// Always dark, like YouTube Music and the Morphe settings.
private const val ACTIVITY_THEME = "@android:style/Theme.DeviceDefault.NoActionBar"
internal const val SETTINGS_ACTION = "com.n2k02.ytmvpn.SETTINGS"
internal const val PREFERENCE_KEY = "n2k02_vpn"
internal const val PREFERENCE_TITLE = "VPN"
private const val LIBRARY = "libn2k02vpn.so"
private val SUPPORTED_ABIS = setOf("arm64-v8a", "armeabi-v7a", "x86_64")

private val YOUTUBE_MUSIC = Compatibility(
    name = "YouTube Music",
    packageName = "com.google.android.apps.youtube.music",
    apkFileType = ApkFileType.APK_REQUIRED,
    appIconColor = 0xFF0000,
    // The same versions as the Morphe patches, since both are applied together.
    targets = listOf(
        AppTarget(version = "9.51.51", minSdk = 28, isExperimental = true),
        AppTarget(version = "9.50.51", minSdk = 28, isExperimental = true),
        AppTarget(version = "9.44.56", minSdk = 26, isExperimental = true),
        AppTarget(version = "9.35.54", minSdk = 26),
        AppTarget(version = "9.15.51", minSdk = 26),
    )
)

@Suppress("unused")
val vpnPatch = patch(
    name = "Built-in VPN",
    description = "Adds a VPN entry to the Morphe settings that sends the app's traffic through a " +
        "WireGuard server, without affecting other apps. Also include the Network proxy patch of " +
        "Morphe, but leave its setting off, so that requests made by other patches use the VPN too.",
    default = true
) {
    compatibleWith(YOUTUBE_MUSIC)

    extendWith("extensions/extension.mpe")

    execute {
        // Fail while patching, instead of with a missing method when the app starts.
        SetProxyOptionsFingerprint.method
        CreateHttpProxyFingerprint.method

        addNativeLibrary()

        resourceXml("AndroidManifest.xml").use { manifest ->
            val application = manifest.elements("application").first()
            application.appendChild("activity") {
                setAttribute("android:name", LOGIN_ACTIVITY)
                setAttribute("android:exported", "false")
                setAttribute("android:theme", ACTIVITY_THEME)
                // Turning the phone must not reload the page while signing in.
                setAttribute("android:configChanges", "orientation|screenSize|smallestScreenSize|screenLayout|keyboardHidden|uiMode")
            }
            application.appendChild("activity") {
                setAttribute("android:name", SETTINGS_ACTIVITY)
                // Opened by action, as other patches can rename the package. An action only finds
                // exported activities on Android 14+. The page takes no input from the caller.
                setAttribute("android:exported", "true")
                setAttribute("android:label", "VPN")
                setAttribute("android:theme", ACTIVITY_THEME)
                appendChild("intent-filter") {
                    appendChild("action") { setAttribute("android:name", SETTINGS_ACTION) }
                    appendChild("category") {
                        setAttribute("android:name", "android.intent.category.DEFAULT")
                    }
                }
            }
        }

        copyBundled("ytmvpn-res/drawable/$ICON.xml", "res/drawable/$ICON.xml")

        // Morphe reads this when it finalizes, which is after every patch has executed.
        val declarations = resourceFile(ADD_ON_PREFERENCES_FILE, copy = false)
        declarations.writeText(declareMorpheEntry(declarations.takeIf { it.isFile }?.readText()))

        BuildExperimentalFingerprint.method.addInstruction(
            0,
            "invoke-static { p0 }, $EXTENSION_CLASS->configure($CRONET_BUILDER_CLASS)V"
        )
    }
}

/** Adds the engine for each ABI that the app has native libraries for. */
private fun addNativeLibrary() {
    val abis = listApkEntries("lib/")
        .mapNotNullTo(mutableSetOf()) { it.split('/').getOrNull(1) }
        .intersect(SUPPORTED_ABIS)
    if (abis.isEmpty()) throw PatchException("The app has no native libraries for a supported ABI")

    abis.forEach { abi ->
        copyBundled("ytmvpn/lib/$abi/$LIBRARY", "lib/$abi/$LIBRARY")
    }
}

private fun copyBundled(source: String, target: String) {
    val stream = BuildExperimentalFingerprint::class.java.classLoader!!.getResourceAsStream(source)
        ?: throw PatchException("Missing $source. The native library is built by native/build-android.sh")
    val file = resourceFile(target, copy = false)
    file.parentFile.mkdirs()
    stream.use { input -> file.outputStream().use(input::copyTo) }
}
