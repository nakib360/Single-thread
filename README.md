<p align="center">
  <img src="docs/logo.svg" alt="Single Thread logo" width="128" height="128">
</p>

<h1 align="center">Single Thread</h1>

<p align="center">
  Only the app in front gets internet — everything else is held back.
  A tiny local-VPN guard for low-RAM Android phones.
</p>

<p align="center">
  <strong>Version 1.0.0</strong> · APK ~299 KB · Android 10+ (minSdk 29) · arm64
</p>

## Why Single Thread?

On a 2 GB RAM phone (built for a Realme C11), turning mobile data on
makes every app sync at once — the phone hangs, freezes, or shows a
black screen. Single Thread solves just that one problem: at any
moment, only the foreground app (plus your whitelist) can use the
internet. Background apps are refused fast, so they stop retrying
and stop fighting for RAM.

- **~299 KB APK** — R8-minified, single arm64 native library
- **Rust core** — packet decisions and the packet engine run in a
  small native library; Kotlin is only the Android shell
- **No account, no server, no telemetry** — everything stays on the
  phone; the only network traffic the app itself makes is forwarding
  blocked apps' own DNS queries (see below)
- **Setup and forget** — foreground service, boot receiver, and
  Always-on VPN support so the guard comes back on its own

## How it works

1. Single Thread starts a local VPN (TUN interface) — no traffic
   leaves the phone through any server.
2. Every blockable app **except** the foreground app and your
   whitelist is routed into the TUN, where its traffic is refused
   immediately (TCP RST / ICMP unreachable), so apps fail fast
   instead of retrying in the background.
3. The foreground app and whitelisted apps bypass the VPN entirely
   and use the network directly, at full speed.
4. When you switch apps, access switches with you (checked every
   second). On the home screen, no app is online except the
   whitelist.

Google Play services, the launcher, and the default dialer/SMS apps
are never blocked — foreground apps depend on them.

## DNS is never blocked, never overridden

This is a hard rule of the design:

- The VPN builder sets **no DNS server**. Per Android docs, "If none
  is set, the DNS servers of the default network will be used" — so
  the phone's own DNS / Private DNS setting (AdGuard, Cloudflare,
  ISP default, Automatic, Off — anything) works exactly as without
  this app. No DNS server is hardcoded anywhere.
- Only packages with their own app UID can be blocked. System UIDs
  are never routed into the TUN, so the system resolver and strict
  Private DNS (DNS-over-TLS) validation bypass the VPN untouched.
- A blocked app doing its own DNS (UDP/TCP port 53 or 853) has those
  packets forwarded unchanged, on protected sockets, to the exact
  server it chose. Only its other traffic is refused.
- DNS-over-HTTPS (port 443) is indistinguishable from web traffic
  and is refused like other traffic; browsers then fall back to the
  system resolver, which is unaffected.

The `INTERNET` permission exists for that DNS forwarding and for
the auto-update check below. Nothing else is sent anywhere.

## Features

- **Foreground-only internet** — realtime switching as you move
  between apps
- **Whitelist** — apps you choose (e.g. WhatsApp) always stay online,
  with search to find them quickly
- **Pinned notification** — shows only the name(s) of the app(s)
  currently online (foreground + whitelist), updated on every
  switch; monochrome shield icon, no extra clutter
- **Survives recents swipe / cache clear** — foreground service,
  restart on task removal, exact-alarm watchdog, boot receiver;
  the setup screen guides you through battery exemption, Always-on
  VPN, and auto-start
- **Honest status** — the app verifies the guard is actually alive
  (heartbeat) instead of trusting a stored flag, so it never shows
  a false "ON"
- **Safe states** — if foreground detection fails, access falls
  back to whitelist-only after a short grace period instead of
  leaving a stale app online; if Usage access is missing, the
  guard pauses (fail-open) rather than blocking everything
- **English / Bangla UI** — in-app language toggle
- **Auto-restart after reboot** — enable Always-on VPN for best
  results (do **not** enable "Block connections without VPN")
- **Auto-update** — once a day the app checks GitHub Releases for
  a newer version. If one exists you get a notification (tap to
  download with progress in the notification, no app opening), and
  opening the app shows an "Update available" popup whose
  "Update now" button downloads with progress inside the popup
  itself. Both end at the system installer, which you confirm.
  Turn it off in the Updates card and no check ever runs

## Install

1. Install the APK (allow "install from unknown sources" if asked).
   Google Play Protect may show a scan prompt for sideloaded apps —
   choose **Install anyway / Install without scanning**.
2. Open Single Thread and tap **Turn ON**.
3. Grant **Usage access** (so it can see which app is in front).
   Without it the guard pauses instead of blocking everything.
4. Accept the VPN consent dialog.
5. Recommended: complete the setup checklist in the app — battery
   exemption, Always-on VPN
   (Settings → Network → VPN → Single Thread → Always-on VPN),
   and auto-start on OEM skins that offer it.
6. Optional: add apps like WhatsApp to the whitelist so they stay
   online in the background.

> Note: the APK is arm64-only (64-bit phones). It will not install
> on 32-bit-only devices. Only one VPN can run at a time on
> Android, so Single Thread cannot run alongside another VPN app.

## Architecture

| Layer | What it does |
|---|---|
| Kotlin (thin) | `ThreadVpnService` (local VPN, foreground detection, DNS forwarding), `MainActivity` (setup, whitelist, settings, update popup), `UpdateCheck` (GitHub Release auto-update), boot/job receivers |
| Rust core (`rust-core/`) | Blocked-set decision + packet engine (IPv4/IPv6 parsing, refuse-packet generation), compiled to `libsinglethread_core.so`, called via JNI with zero external crates |

- minSdk 29 (Android 10), targetSdk 34, ABI: arm64-v8a
- A Kotlin fallback mirrors the Rust packet engine, and host tests
  verify both produce equivalent results

## Build

Manual pipeline only — there is no Gradle build in this repo.
Requirements: JDK 17, Android SDK platform 34 + build-tools
34.0.0, NDK 26.3.11579264, kotlinc, cargo with the
`aarch64-linux-android` target, and the signing keystore
(`singlethread.keystore`, not in git).

```sh
export SINGLETHREAD_KEYSTORE_PASSWORD='<your keystore password>'
bash build-apk.sh
```

Tool paths default to `~/tools` and `~/Android/sdk`; override with
`JAVA_HOME`, `ANDROID_HOME`, `KOTLINC`, `ANDROID_NDK_HOME`.
`build-apk.sh` runs the manual pipeline — Rust `.so` → aapt2 →
kotlinc (including generated `R.java`) → R8 → zipalign → apksigner
(v1+v2+v3, verified at the end).

The signing keystore is **not committed to git**; its password is
read from the `SINGLETHREAD_KEYSTORE_PASSWORD` environment
variable. Updates must be signed with the same key or Android will
refuse to install them over the old version — keep a private backup
of the keystore.

### Tests

- Rust: `cd rust-core && cargo test --release`
- Packet engine (host JVM):
  `kotlinc app/src/main/java/com/nakib/singlethread/PacketEngine.kt tools/RustCoreStub.kt tools/PacketEngineTest.kt -include-runtime -d /tmp/pet.jar && java -jar /tmp/pet.jar`

A GitHub Actions workflow (`.github/workflows/ci.yml`) is prepared
in this repo to run both test suites and validate the build
scripts, but it is **not yet active on GitHub**: the workflow file
still needs to be uploaded there (the automation that pushes code
here lacks workflows permission), so no CI runs on push yet. Until
then, run the two test commands above locally.

## Known limitations

- **Not complete network isolation.** Blocked apps' own DNS
  (port 53/853) is forwarded unchanged by design, so DNS-based
  tunnelling over those ports is theoretically possible. That is
  the accepted trade-off for never breaking the phone's DNS.
- **TCP DNS proxy is purpose-built, not a full TCP stack.** It
  reassembles the client stream in order (bounded reorder buffer),
  retransmits unacked server segments on duplicate ACK / timeout,
  and handles FIN/RST and port reuse — but has no window scaling,
  SACK, or congestion control. Long-lived DNS-over-TLS connections
  idle out after 30 s and reconnect, which DoT clients handle
  routinely.
- **Split-screen / PiP:** only one foreground app is recognised;
  the second visible app stays blocked unless whitelisted.
- **Background notifications** from non-whitelisted apps arrive
  only when you open them — that is the point of the app, but be
  aware of it.
- **OEM background killers** (e.g. ColorOS) and force-stop can
  still stop the guard; Always-on VPN + auto-start + battery
  exemption (setup screen) are the strongest available protection.
  Clearing app storage resets settings — Android cannot prevent
  that.
- Foreground detection polls every 1 s; battery cost is small but
  real.
- arm64-only APK: 32-bit-only devices are not supported.
- Tested on a Realme C11 (2 GB RAM) by the author; broader
  real-device coverage is still limited — reports welcome.
