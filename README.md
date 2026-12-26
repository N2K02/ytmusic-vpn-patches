# N2K02 YT Music VPN patch

An unofficial patch, compatible with Morphe, that puts a WireGuard VPN inside YouTube Music.
Only YouTube Music uses it. There is no Android VPN connection, and other apps are unaffected.

## Use it

1. In Morphe Manager, add `https://github.com/N2K02/ytmusic-vpn-patches` as a source, next to the Morphe patches.
   Turn on pre-releases for it to test versions from the `dev` branch.
2. Patch YouTube Music with both sources. Include **Built-in VPN**, and include Morphe's **Network proxy**.
3. In YouTube Music, open Settings > VPN, or the VPN entry at the end of the Morphe settings, and import one or more WireGuard `.conf` files.
   **Get a free VPN** opens Proton VPN, where the free plan can create them.
4. The VPNs are tested, and the fastest is offered. **Find the best VPN** tests them again.

Leave the *setting* of Network proxy off. The patch is only needed so that requests made by other
Morphe patches, such as stream spoofing, use the VPN too. If the setting is on, the two compete.

## What to expect

- When the VPN is on but down, traffic is blocked instead of connecting directly.
- If the VPN in use stops working, the next one in the list takes over by itself.
- "Connected" is only shown after a real handshake with the server.
- Configurations are encrypted with the Android Keystore and are not part of settings exports.
- Not covered: Google sign-in and push messages (MicroG is a separate app), Cast, web pages opened by
  the app, and code that does not use the app's Cronet network stack.

## Build

    cd native && go test ./tunnel && cd ..
    ANDROID_NDK_HOME=/path/to/ndk native/build-android.sh
    ./gradlew :extensions:extension:testDebugUnitTest :patches:test buildAndroid

<!-- PATCHES_START -->
> **[v1.0.0-dev.3](https://github.com/N2K02/ytmusic-vpn-patches/releases/tag/v1.0.0-dev.3)**&nbsp;&nbsp;&middot;&nbsp;&nbsp;`dev`&nbsp;&nbsp;&middot;&nbsp;&nbsp;**1 patch** across **1 app**&nbsp;&nbsp;&middot;&nbsp;&nbsp;[Full details](PATCHES.md)

| # | App | Patches | Version | Package |
|---|---|---|---|---|
| 1 | [**YouTube Music**](PATCHES.md#youtube-music-comgoogleandroidappsyoutubemusic) | 1 | `experimental 9.51.51`, `experimental 9.50.51`, `experimental 9.44.56`, `9.35.54`, `9.15.51` | [`com.google.android.apps.youtube.music`](https://play.google.com/store/apps/details?id=com.google.android.apps.youtube.music) |
<!-- PATCHES_END -->

## License

[GNU General Public License v3.0](LICENSE). Uses code of the Morphe patches, see [NOTICE](NOTICE).
Contains [wireguard-go](https://git.zx2c4.com/wireguard-go) (MIT) and [gVisor](https://gvisor.dev) (Apache 2.0).
WireGuard is a registered trademark of Jason A. Donenfeld. Not affiliated with Morphe, Google or WireGuard.
