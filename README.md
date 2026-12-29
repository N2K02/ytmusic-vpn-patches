# N2K02 YT Music VPN patch

An unofficial patch, compatible with Morphe, that puts a WireGuard VPN inside YouTube Music.
Only YouTube Music uses it. There is no Android VPN connection, and other apps are unaffected.

## Use it

1. In Morphe Manager, add `https://github.com/N2K02/ytmusic-vpn-patches` as a source, next to the Morphe patches.
   Turn on pre-releases for it to test versions from the `dev` branch.
2. Patch YouTube Music with both sources. Include **Built-in VPN**, and include Morphe's **Network proxy**.
3. In YouTube Music, open the Morphe settings and tap **VPN** under Miscellaneous.
4. Tap **Sign in to Proton VPN (free)** and sign in. The VPN is set up with Proton's default settings
   for the best servers of your plan, turned on, and the app restarts.

Other providers work too: import their WireGuard `.conf` files, and use **Find the fastest VPN** to compare them.

The sign-in is Proton's own web page, and the patch does not read what is typed there. The app then stays
signed in: the session is stored encrypted on the phone, renewed like the website does, and only used for the
server list and for registering VPN keys named "YouTube Music" (listed and revocable at
account.protonvpn.com > Downloads). **Sign out and remove** ends the session. This is not an official Proton
feature, and it can stop working when Proton changes its website.

Once a day, or when nothing works, servers that Proton removed or that did not respond are replaced, in the same
country if possible. A **favourite** is always used first, and **Add a country** offers what your plan includes.

Leave the *setting* of Network proxy off. The patch is only needed so that requests made by other
Morphe patches, such as stream spoofing, use the VPN too. If the setting is on, the two compete.

## Versions

The versions in the table below are the ones that the Morphe patches support. Other versions can be patched too, but
are experimental. On very old ones, such as 7.29.52, the VPN is skipped with a warning and the other patches are
still applied, as the network library of those versions has no proxy support. The VPN entry is part of the Morphe
settings, so those have to work with the version as well.

## What to expect

- When the VPN is on but down, traffic is blocked instead of connecting directly.
- If the VPN in use stops working, the next one in the list takes over by itself.
- Without a network, the VPN waits and does nothing. It keeps its connection when the phone changes to another
  network, and connects at once when there is one again.
- If a network blocks the usual WireGuard port, other ports of Proton are tried.
- "Connected" is only shown after a real handshake with the server.
- A server counts as working only if it lets a secure connection to YouTube through. One that accepts connections
  and then closes them is skipped, also when it starts doing that later.
- Servers can be switched without restarting the app. If the chosen one does not respond, the one that
  worked before is used again.
- The log (tag `N2K02 VPN`) tells why a server failed. It never contains keys, addresses or websites.
  After a crash of the engine, it tells the reason each time the app starts, for two weeks.
- **Check that I'm hidden** asks Cloudflare which address it sees, once through the VPN and once directly,
  and compares the two. It only runs when tapped.
- Configurations are encrypted with the Android Keystore and are not part of settings exports.
- Not covered: Google sign-in and push messages (MicroG is a separate app), Cast, web pages opened by
  the app, and code that does not use the app's Cronet network stack.

## Build

    cd native && go test ./crash ./netstack ./proton ./tunnel && cd ..
    ANDROID_NDK_HOME=/path/to/ndk native/build-android.sh
    ./gradlew :extensions:extension:testDebugUnitTest :patches:test buildAndroid

<!-- PATCHES_START -->
> **[v1.1.1-dev.1](https://github.com/N2K02/ytmusic-vpn-patches/releases/tag/v1.1.1-dev.1)**&nbsp;&nbsp;&middot;&nbsp;&nbsp;`dev`&nbsp;&nbsp;&middot;&nbsp;&nbsp;**1 patch** across **1 app**&nbsp;&nbsp;&middot;&nbsp;&nbsp;[Full details](PATCHES.md)

| # | App | Patches | Version | Package |
|---|---|---|---|---|
| 1 | [**YouTube Music**](PATCHES.md#youtube-music-comgoogleandroidappsyoutubemusic) | 1 | `experimental 9.51.51`, `experimental 9.50.51`, `experimental 9.44.56`, `9.35.54`, `9.15.51` | [`com.google.android.apps.youtube.music`](https://play.google.com/store/apps/details?id=com.google.android.apps.youtube.music) |
<!-- PATCHES_END -->

## License

[GNU General Public License v3.0](LICENSE). Uses code of the Morphe patches, see [NOTICE](NOTICE).
Contains [wireguard-go](https://git.zx2c4.com/wireguard-go) (MIT) and [gVisor](https://gvisor.dev) (Apache 2.0).
WireGuard is a registered trademark of Jason A. Donenfeld. Not affiliated with Morphe, Google or WireGuard.
