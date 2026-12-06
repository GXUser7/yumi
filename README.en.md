<div align="center">

<img src="docs/icon.svg" width="112" alt="Yumi">

# Yumi

**An Android VPN client on the Xray core that fixes itself.**

Subscriptions, servers from a link or a QR code, your own DNS resolvers, a television with the phone as its remote —<br>in Material 3 Expressive, with a tunnel that leaves a failed server while you are not looking.

<br>

[![Release](https://img.shields.io/github/v/release/GXUser7/yumi?style=flat-square&label=release&labelColor=13172B&color=8EB4FF)](https://github.com/GXUser7/yumi/releases/latest)
[![Downloads](https://img.shields.io/github/downloads/GXUser7/yumi/total?style=flat-square&label=downloads&labelColor=13172B&color=8EB4FF)](https://github.com/GXUser7/yumi/releases)
[![Android 8.0+](https://img.shields.io/badge/Android-8.0%2B-8EB4FF?style=flat-square&labelColor=13172B)](#installation)
[![Xray-core](https://img.shields.io/badge/core-Xray-8EB4FF?style=flat-square&labelColor=13172B)](https://github.com/XTLS/Xray-core)
[![Jetpack Compose](https://img.shields.io/badge/Jetpack%20Compose-Material%203%20Expressive-8EB4FF?style=flat-square&labelColor=13172B)](#building-from-source)
[![License](https://img.shields.io/github/license/GXUser7/yumi?style=flat-square&label=license&labelColor=13172B&color=8EB4FF)](#license)
[![Telegram](https://img.shields.io/badge/Telegram-channel-8EB4FF?style=flat-square&labelColor=13172B&logo=telegram&logoColor=white)](https://t.me/MaterialYouCloud)
[![Obtainium](https://img.shields.io/badge/Obtainium-install-8EB4FF?style=flat-square&labelColor=13172B)](https://apps.obtainium.imranr.dev/redirect?r=obtainium://app/%7B%22id%22%3A%22com.mydrop.vpn%22%2C%22url%22%3A%22https%3A%2F%2Fgithub.com%2FGXUser7%2Fyumi%22%2C%22author%22%3A%22GXUser7%22%2C%22name%22%3A%22Yumi%22%2C%22additionalSettings%22%3A%22%7B%5C%22includePrereleases%5C%22%3Afalse%2C%5C%22fallbackToOlderReleases%5C%22%3Atrue%2C%5C%22filterReleaseTitlesByRegEx%5C%22%3A%5C%22%5C%22%2C%5C%22filterReleaseNotesByRegEx%5C%22%3A%5C%22%5C%22%2C%5C%22verifyLatestTag%5C%22%3Afalse%2C%5C%22dontSortReleasesList%5C%22%3Afalse%2C%5C%22useLatestAssetDateAsReleaseDate%5C%22%3Afalse%2C%5C%22trackOnly%5C%22%3Afalse%2C%5C%22versionExtractionRegEx%5C%22%3A%5C%22%5C%22%2C%5C%22matchGroupToUse%5C%22%3A%5C%22%5C%22%2C%5C%22versionDetection%5C%22%3Atrue%2C%5C%22releaseDateAsVersion%5C%22%3Afalse%2C%5C%22useVersionCodeAsOSVersion%5C%22%3Afalse%2C%5C%22apkFilterRegEx%5C%22%3A%5C%22%5Eyumi-%5B0-9%5D%5C%22%2C%5C%22invertAPKFilter%5C%22%3Afalse%2C%5C%22autoApkFilterByArch%5C%22%3Atrue%2C%5C%22shizukuPretendToBeGooglePlay%5C%22%3Afalse%2C%5C%22exemptFromBackgroundUpdates%5C%22%3Afalse%2C%5C%22skipUpdateNotifications%5C%22%3Afalse%7D%22%7D)

<br>

### [Download the latest release](https://github.com/GXUser7/yumi/releases/latest)

[For everyone](#easy-for-parents-and-non-technical-users) &nbsp;·&nbsp; [Features](#features) &nbsp;·&nbsp; [Television](#on-a-television) &nbsp;·&nbsp; [Privacy](#privacy) &nbsp;·&nbsp; [Installation](#installation) &nbsp;·&nbsp; [Building](#building-from-source) &nbsp;·&nbsp; [Русский](README.md)

<br>

<img src="docs/banner-v2.png" width="100%" alt="Tunnel off, server list, protected connection, session statistics and geo-zones map">

</div>

<br>

## Why Yumi

<table>
  <tr>
    <td width="33%" valign="top">
      <h3>It fixes itself</h3>
      Every twenty seconds it checks that data really flows through the tunnel, and moves off a failed server onto a working one. Then it tells you it did.
    </td>
    <td width="33%" valign="top">
      <h3>Almost any subscription</h3>
      VLESS, VMess, Trojan, Shadowsocks, Hysteria2, WireGuard; REALITY and XHTTP; subscriptions as links, Clash YAML, Xray JSON and SIP008.
    </td>
    <td width="33%" valign="top">
      <h3>Nothing extra leaves the phone</h3>
      No statistics, no analytics. Servers and keys stay out of Google's backup, and the device identifier panels see is random.
    </td>
  </tr>
</table>

<br>

## Easy for parents and non-technical users

<table>
  <tr>
    <td width="62%" valign="middle">

Set Yumi up once — for yourself, your parents, or anyone who never wants to touch networking terminology — and forget about "it stopped working again" calls.

- **“Breeze” settings mode:** enabled by default, showing only the essentials in plain words (“Smart” mode for local sites and banking, ad blocking, app selection, fastest-server auto-pick, and automatic stall recovery). Full fine-grained controls are one tap away under **“Under the hood”** and stay completely in sync.
- **“Recommended” hints and smart defaults out of the box:** optimal routing, encrypted DNS lookup, and subscription auto-refresh are turned on from first launch, while clean “Recommended” badges show which switches are best left alone (and can be hidden with one toggle).
- **Filters + automatic failover:** pick the countries you want once in Servers and turn on “Fix stalled connection” — when a server stalls or mobile whitelists kick in, Yumi moves to a live server inside your filter on its own.
- **One button and a TV remote:** one big Connect button on the home screen, routing databases download and apply automatically, and the television can be driven entirely from the phone.

</td>
    <td width="38%" align="center"><img src="docs/screenshots/settings-v2.jpg" width="260" alt="Settings in Breeze mode"></td>
  </tr>
</table>

<br>

## Features

<table>
  <tr>
    <td width="62%" valign="middle">

### Connecting

- **One button** brings up a tunnel on the [Xray](https://github.com/XTLS/Xray-core) core.
- **Changing servers on a live tunnel does not break the connection:** the servers live in the configuration as a group, and moving between them is a pointer swap inside the core. The DNS cache and open connections stay put; the traffic counters and session timer do not reset.
- **Live DPI circumvention tuning:** global browser-fingerprint override (**uTLS** — 10 profiles plus Auto from the link) and **packet fragmentation** (`TLS Hello` or all packets, built-in presets plus manual length, interval and chunk limit) apply on a running tunnel without manual reconnection.
- **Routing:** everything through the tunnel, everything direct, or by rules — Russian sites and addresses go around the VPN.
- **A quick settings tile and 1×1 home-screen widget**, auto-start on boot and support for "Always-on VPN".

</td>
    <td width="38%" align="center"><img src="docs/screenshots/tunnel-off-v2.jpg" width="260" alt="Tunnel off"></td>
  </tr>
</table>

<table>
  <tr>
    <td width="38%" align="center"><img src="docs/screenshots/subscriptions-v2.jpg" width="260" alt="Subscriptions"></td>
    <td width="62%" valign="middle">

### Servers and subscriptions

- **You can add almost anything:** `vless://`, `vmess://`, `trojan://`, `ss://`, `hysteria2://`, `wireguard://`, `socks://`, `http://` — by pasting or by QR code; everything except `http://` is also caught when you tap such a link in another app. The scanner in Add also pairs an Android TV and transfers subscriptions to it.
- **Subscriptions in any format panels use:** a list of links (base64 or plain text), **Clash YAML**, **Xray/v2ray JSON**, **SIP008**. Say what you are pasting, or leave the detection to the app — including panels that deliver fragmentation and transport extras for Happ.
- **Transports and options:** TCP/RAW, WebSocket, gRPC (`multiMode` and `authority`), HTTPUpgrade, **XHTTP** (splithttp, `extra` and `downloadSettings`), mKCP, QUIC — with TLS, post-quantum VLESS `encryption`, REALITY (`mldsa65Verify`), ECH, Vision, browser-fingerprint mimicry (uTLS) and provider-supplied fragmentation.
- **Filters and persisted selection:** include or exclude countries and protocols; latency checks, fastest-server auto-pick and automatic failover all respect active filters, while collapsed subscriptions are skipped during bulk probes.
- **Honest about what the core cannot do:** TUIC, AnyTLS, ShadowTLS, Hysteria v1, SSH and sing-box JSON subscriptions are filtered out when added and written to the journal, rather than sitting in the list quietly not working.

</td>
  </tr>
</table>

<table>
  <tr>
    <td width="62%" valign="middle">

### It fixes itself

- **A check through the tunnel:** every twenty seconds the app pulls a page through it — a server can answer on its port while carrying nothing at all. Two failures in a row, the second three seconds after the first, and the tunnel moves to a working server from a replacement list you pick by hand.
- **It does not blame a server for somebody else's fault:** with no internet (a lift, a tube station) the checks pause, a change of network closes the old connections at once, stalled sockets reset after sleep or Doze, and when nothing answers at all the app stays put.
- **Your own servers for mobile data:** on a cellular network the tunnel moves onto these and stays within them; back on Wi-Fi it returns to the ordinary list.
- **Whitelist geo-zones and city map:** maps cellular drop areas locally on the device (with optional background location and cell-tower anchors under GPS jamming), switches early onto the **mobile server list**, and returns to an ordinary server outside zones. **Important:** geo-zones work when automatic failed-server replacement is enabled and a mobile server list is configured.
- **A fallback resolver:** if your DNS — or, with provider routing on, the provider's — stops answering, the app moves to `1.1.1.1` until the next reconnection, and says so.
- **Notices about what it repaired by itself** — a replaced server, a replaced resolver, an emptied list, a new version; four separate switches.

</td>
    <td width="38%" align="center"><img src="docs/screenshots/connected-v2.jpg" width="260" alt="Connected"></td>
  </tr>
</table>

<details>
<summary><b>More: why it works this way</b></summary>

<br>

**Why the check pulls data instead of pinging a port.** A server can answer on its port while
carrying nothing at all. From the outside such a server looks alive, and only a request through it
shows that traffic is not getting anywhere.

**Why cellular rather than metered.** "Metered" describes a billing arrangement rather than a
network, so a temporarily unmetered 5G plan and a home Wi-Fi marked as limited both stay out of it.
The move waits for the network to settle — four seconds onto cellular, twelve on the way back —
because at the edge of coverage a phone flickers between networks for as long as somebody stands
there. With the screen off the move is deferred: some firmwares switch Wi-Fi off along with the
screen and fall back to cellular.

**Why a fallback resolver.** A dead resolver is the one failure changing servers cannot fix, and the
least visible: every site stops opening while the tunnel demonstrably carries traffic. So the health
check has a second half that resolves a name through the DNS the tunnel is using: your own, or the
provider's when provider routing is on and the subscription sent one.

**Why notices.** The whole value of moving off a failed server is that nobody is watching when it
happens — which is exactly why nobody learns that it did.

</details>

<table>
  <tr>
    <td width="38%" align="center"><img src="docs/screenshots/speed-v2.jpg" width="260" alt="Speed test"></td>
    <td width="62%" valign="middle">

### Latency and speed

- **Latency three ways:** a TCP handshake, a full TLS handshake (for REALITY that is the difference between "the port is open" and "the disguise works") and the median of three probes; QUIC nodes are checked with a UDP probe.
- **Speed through the selected server,** not past the tunnel: download, upload, response time and jitter with a dial gauge and a live chart.
- **Session statistics:** what came in and went out during the connection, with the routing mode at hand.

</td>
  </tr>
</table>

<table>
  <tr>
    <td width="62%" valign="middle">

### DNS and routing

- **DNS resolvers are objects just like servers:** added by a link (a DoH address, `tcp://`, `udp://`, a bare address or an `sdns://` stamp), stored as a list and switched with a single tap, including on a live tunnel.
- **Server address lookup via DoH** (enabled by default): resolves the server IP over encrypted HTTPS DNS with TTL caching so operator DNS tampering does not break connections.
- **No quiet downgrades:** DNS-over-TLS and DNS-over-QUIC are not in this core, so `tls://` and `quic://` are refused when added rather than turned into plain UDP.
- **"Direct" plus your own DNS** — no VPN, but the resolver you want: traffic leaves from your ordinary address while names are resolved by the service you picked.
- **Custom routing rules:** separate Via VPN, Direct and Block lists for sites, IPs and `geosite:` / `geoip:` categories that take priority over the global routing mode and provider rules; addresses can be added in one tap straight from the live Connections log.
- **Provider routing** (enabled by default): when a subscription sends its own rules and DNS — the way panels send them to Happ — those go first and your own settings after them. A rule the core could not read is left out on its own instead of taking the tunnel down.
- **Routing databases** (`geoip.dat` and `geosite.dat`, some 24 MB) are fetched on their own and immediately applied to an active tunnel without reconnecting by hand; settings show whether they are on disk, with a button to refresh. Until they are there, the country rules are left out of the configuration — and that is shown rather than hidden.
- **Also:** local network bypass, ad-domain blocking and per-app split tunnelling with IP-leak protection.

</td>
    <td width="38%" align="center"><img src="docs/screenshots/rules-v2.jpg" width="260" alt="Custom routing rules"></td>
  </tr>
</table>

### And also

- **Two settings modes:** the plain-language **“Breeze”** mode (default) with hideable “Recommended” badges and the full **“Under the hood”** mode, kept completely in sync.
- **Updates from inside the app:** there is no store, so a check every twelve hours or on a button, a download, and a handover to the system installer.
- **English and Russian** — the system language by default, or pick one in settings.
- **A dark theme with an AMOLED mode** and a palette taken from the system wallpaper.
- **The core's journal** right inside the app.

<details>
<summary><b>More screens</b></summary>
<br>
<table>
  <tr>
    <td align="center"><img src="docs/screenshots/servers-v2.jpg" width="175" alt="Server list"><br><sub>Servers</sub></td>
    <td align="center"><img src="docs/screenshots/session-v2.jpg" width="175" alt="Session statistics"><br><sub>Session</sub></td>
    <td align="center"><img src="docs/screenshots/zones-map-v2.jpg" width="175" alt="Whitelist geo-zones map"><br><sub>Geo-zones map</sub></td>
    <td align="center"><img src="docs/screenshots/failover-v2.jpg" width="175" alt="Automatic server replacement"><br><sub>Failover</sub></td>
    <td align="center"><img src="docs/screenshots/split-tunneling-v2.jpg" width="175" alt="Per-app split tunnelling"><br><sub>Split tunnelling</sub></td>
  </tr>
</table>
</details>

<br>

## On a television

A separate Android TV app — the **yumi-tv** file in the same release. Driven from the TV remote,
the subscription travels over from the phone by QR code, seven built-in palettes, and subscriptions
refresh as soon as the app opens.

<table>
  <tr>
    <td width="50%"><img src="docs/screenshots/tv-connect.png" alt="Connecting on a television"></td>
    <td width="50%"><img src="docs/screenshots/tv-servers.png" alt="Servers on a television"></td>
  </tr>
  <tr>
    <td><img src="docs/screenshots/tv-pairing.png" alt="Subscriptions on a television"></td>
    <td><img src="docs/screenshots/tv-settings.png" alt="Settings on a television"></td>
  </tr>
</table>

### The phone as a remote

Once, scan the code from Settings → Phone remote on the television through Subscriptions → Add →
Scan on the phone. You can pair multiple televisions: the phone finds them on the local network on
its own, and the remote gives you connection controls, servers, subscriptions and TV settings
(including uTLS fingerprint and fragmentation) without getting up from the sofa.

<p align="center">
  <img src="docs/screenshots/tv-remote-pairing.png" width="420" alt="Pairing code on the television">
  &nbsp;
  <img src="docs/screenshots/remote-pairing.png" width="150" alt="The phone found the television">
  &nbsp;
  <img src="docs/screenshots/remote.png" width="150" alt="The remote on the phone">
</p>

<br>

## Privacy

**The app collects no statistics and sends no data about you anywhere.** Servers, subscriptions and
keys live only on the phone: Android backup is turned off for them, so they reach neither Google's
cloud nor a new handset during a device-to-device transfer.

Geo-zones, coordinates and cell-tower anchors — if you turn on the city zones map — are also
processed and stored strictly on the device; they never leave the phone and are used solely to switch
servers on cellular networks.

The connections it makes on its own: refreshing your subscriptions, measuring latency to your
servers and — if you start it — measuring speed through `speed.cloudflare.com`. All of them go
around the tunnel: otherwise the measurement would be measuring itself, and a subscription refresh
would travel through the very server it hands out.

One exception, and it is needed where the internet is handed out by allow-list: when a subscription
will not open directly, the app repeats the request through its own tunnel. Without that it cannot
be refreshed on such a network at all — the app excludes itself from the tunnel it serves, so its
requests hit the same block as everything else.

Panels that bind to a device receive an `x-hwid` identifier. It is **random and generated once at
install time**: a real device identifier would become a marker by which every panel the user has
ever subscribed to could recognise them.

<br>

## Installation

1. Download `yumi-<version>-arm64-v8a.apk` from the [releases](https://github.com/GXUser7/yumi/releases/latest).
   Almost everybody wants **arm64-v8a**; `armeabi-v7a` is only for very old phones.
   For a television — `yumi-tv-<version>-…apk`.
2. Open the file and allow installation from this source if Android asks.
3. On the first connection the system will ask for VPN permission — the tunnel cannot come up
   without it.

Android 8.0 or newer is required. Updates install over the top; servers and settings are kept.

**Via [Obtainium](https://obtainium.imranr.dev/):** add Yumi in one tap to pick the right ABI automatically and receive direct updates straight from GitHub Releases with the same signing key:
- [Add Yumi (phone) to Obtainium](https://apps.obtainium.imranr.dev/redirect?r=obtainium://app/%7B%22id%22%3A%22com.mydrop.vpn%22%2C%22url%22%3A%22https%3A%2F%2Fgithub.com%2FGXUser7%2Fyumi%22%2C%22author%22%3A%22GXUser7%22%2C%22name%22%3A%22Yumi%22%2C%22additionalSettings%22%3A%22%7B%5C%22includePrereleases%5C%22%3Afalse%2C%5C%22fallbackToOlderReleases%5C%22%3Atrue%2C%5C%22filterReleaseTitlesByRegEx%5C%22%3A%5C%22%5C%22%2C%5C%22filterReleaseNotesByRegEx%5C%22%3A%5C%22%5C%22%2C%5C%22verifyLatestTag%5C%22%3Afalse%2C%5C%22dontSortReleasesList%5C%22%3Afalse%2C%5C%22useLatestAssetDateAsReleaseDate%5C%22%3Afalse%2C%5C%22trackOnly%5C%22%3Afalse%2C%5C%22versionExtractionRegEx%5C%22%3A%5C%22%5C%22%2C%5C%22matchGroupToUse%5C%22%3A%5C%22%5C%22%2C%5C%22versionDetection%5C%22%3Atrue%2C%5C%22releaseDateAsVersion%5C%22%3Afalse%2C%5C%22useVersionCodeAsOSVersion%5C%22%3Afalse%2C%5C%22apkFilterRegEx%5C%22%3A%5C%22%5Eyumi-%5B0-9%5D%5C%22%2C%5C%22invertAPKFilter%5C%22%3Afalse%2C%5C%22autoApkFilterByArch%5C%22%3Atrue%2C%5C%22shizukuPretendToBeGooglePlay%5C%22%3Afalse%2C%5C%22exemptFromBackgroundUpdates%5C%22%3Afalse%2C%5C%22skipUpdateNotifications%5C%22%3Afalse%7D%22%7D)
- [Add Yumi TV (Android TV) to Obtainium](https://apps.obtainium.imranr.dev/redirect?r=obtainium://app/%7B%22id%22%3A%22com.mydrop.vpn.tv%22%2C%22url%22%3A%22https%3A%2F%2Fgithub.com%2FGXUser7%2Fyumi%22%2C%22author%22%3A%22GXUser7%22%2C%22name%22%3A%22Yumi%20TV%22%2C%22additionalSettings%22%3A%22%7B%5C%22includePrereleases%5C%22%3Afalse%2C%5C%22fallbackToOlderReleases%5C%22%3Atrue%2C%5C%22filterReleaseTitlesByRegEx%5C%22%3A%5C%22%5C%22%2C%5C%22filterReleaseNotesByRegEx%5C%22%3A%5C%22%5C%22%2C%5C%22verifyLatestTag%5C%22%3Afalse%2C%5C%22dontSortReleasesList%5C%22%3Afalse%2C%5C%22useLatestAssetDateAsReleaseDate%5C%22%3Afalse%2C%5C%22trackOnly%5C%22%3Afalse%2C%5C%22versionExtractionRegEx%5C%22%3A%5C%22%5C%22%2C%5C%22matchGroupToUse%5C%22%3A%5C%22%5C%22%2C%5C%22versionDetection%5C%22%3Atrue%2C%5C%22releaseDateAsVersion%5C%22%3Afalse%2C%5C%22useVersionCodeAsOSVersion%5C%22%3Afalse%2C%5C%22apkFilterRegEx%5C%22%3A%5C%22%5Eyumi-tv-%5C%22%2C%5C%22invertAPKFilter%5C%22%3Afalse%2C%5C%22autoApkFilterByArch%5C%22%3Atrue%2C%5C%22shizukuPretendToBeGooglePlay%5C%22%3Afalse%2C%5C%22exemptFromBackgroundUpdates%5C%22%3Afalse%2C%5C%22skipUpdateNotifications%5C%22%3Afalse%7D%22%7D)

There is also a Windows version — [yumi-desktop](https://github.com/GXUser7/yumi-desktop) (beta).

<br>

## Building from source

```bash
export JAVA_HOME=~/.gradle/jdks/eclipse_adoptium-21-amd64-linux.2
./gradlew :app:assembleDebug                                              # phone
./gradlew :tv:assembleDebug                                               # television
./gradlew :shared:testDebugUnitTest :app:testDebugUnitTest :tv:testDebugUnitTest
cd core-xray && go test ./...                                             # end-to-end core tests
```

**The core is not in the repository.** Xray publishes no mobile binding, so this one lives here:
the `core-xray/` module, out of which `gomobile bind` produces `shared/libs/libyumi.aar`. That file is
over GitHub's 100 MB per-file limit, so you have to build it yourself and drop it in by hand —
nothing compiles without it, tests included. The build command, and everything else worth knowing
about the internals, is in [DEVELOPMENT.md](DEVELOPMENT.md): why the TUN stack is gvisor, how core
failures are caught, where the geo rules come from, and how all of it is checked without a device.

<br>

## Acknowledgements

The core is [Xray-core](https://github.com/XTLS/Xray-core) by XTLS. The routing databases come
from [v2fly/geoip](https://github.com/v2fly/geoip) and
[v2fly/domain-list-community](https://github.com/v2fly/domain-list-community).
Special thanks to the contributors and testers listed on the in-app Gratitude Board in Settings.

## License

[GNU GPL v3 or later](LICENSE). Copyright © 2026 GXUser7.

<details>
<summary>Why GPL</summary>

<br>

Still not a free choice, though the reason changed along with the core. Xray-core itself is
MPL-2.0, and that alone would have allowed any licence at all. But Xray's Shadowsocks-2022
implementation is built on [`sagernet/sing`](https://github.com/SagerNet/sing), which is GPLv3 or
later, and `libyumi.aar` links it straight into the app along with everything else. So the app as a
whole has to be GPLv3 as well.

In practice that means anyone handing out a built APK owes the source alongside it, under the same
licence.

</details>

---

<sub>Yumi only connects to the servers in your own subscriptions and provides no internet access by itself.</sub>
