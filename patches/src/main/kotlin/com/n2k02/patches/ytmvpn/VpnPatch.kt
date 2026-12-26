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
internal const val SETTINGS_ACTION = "com.n2k02.ytmvpn.SETTINGS"
internal const val PREFERENCE_KEY = "n2k02_vpn"
internal const val PREFERENCE_TITLE = "VPN"
internal const val PREFERENCE_SUMMARY = "WireGuard, for this app only"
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
    description = "Adds a VPN entry to the YouTube Music and Morphe settings that sends the app's traffic through a " +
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
                setAttribute("android:theme", "@android:style/Theme.DeviceDefault.DayNight")
                // Turning the phone must not reload the page while signing in.
                setAttribute("android:configChanges", "orientation|screenSize|smallestScreenSize|screenLayout|keyboardHidden|uiMode")
            }
            application.appendChild("activity") {
                setAttribute("android:name", SETTINGS_ACTIVITY)
                // Opened by action, as other patches can rename the package. An action only finds
                // exported activities on Android 14+. The page takes no input from the caller.
                setAttribute("android:exported", "true")
                setAttribute("android:label", "VPN")
                setAttribute("android:theme", "@android:style/Theme.DeviceDefault.DayNight")
                appendChild("intent-filter") {
                    appendChild("action") { setAttribute("android:name", SETTINGS_ACTION) }
                    appendChild("category") {
                        setAttribute("android:name", "android.intent.category.DEFAULT")
                    }
                }
            }
        }

        resourceXml("res/xml/settings_headers.xml").use { settings ->
            settings.root.appendChild("Preference") {
                setAttribute("android:key", PREFERENCE_KEY)
                setAttribute("android:title", PREFERENCE_TITLE)
                setAttribute("android:summary", PREFERENCE_SUMMARY)
                appendChild("intent") { setAttribute("android:action", SETTINGS_ACTION) }
            }
        }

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
        val source = "ytmvpn/lib/$abi/$LIBRARY"
        val target = resourceFile("lib/$abi/$LIBRARY", copy = false)
        target.parentFile.mkdirs()
        val stream = BuildExperimentalFingerprint::class.java.classLoader!!.getResourceAsStream(source)
            ?: throw PatchException("Missing $source, run native/build-android.sh before building")
        stream.use { input -> target.outputStream().use(input::copyTo) }
    }
}
