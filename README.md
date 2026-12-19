# Single Thread

একবারে শুধু সামনের অ্যাপ internet পাবে — বাকি সব আটকানো।

A tiny local-VPN guard for low-RAM Android phones (built for a
Realme C11, 2 GB RAM): when mobile data turns on, every app syncs at
once and the phone freezes. Single Thread routes every blockable app
except the foreground app (and your whitelist) into a local TUN
interface and refuses their traffic (TCP RST / ICMP unreachable, so
they fail fast instead of retrying). Allowed apps bypass the VPN and
use the network directly.

## DNS is never blocked, never overridden

- The VPN builder sets **no DNS server**. Per Android docs, "If none
  is set, the DNS servers of the default network will be used" — so
  the phone's own DNS / Private DNS setting (AdGuard, Cloudflare,
  ISP default, Automatic, Off — anything) works exactly as without
  this app. No DNS server is hardcoded anywhere.
- Only packages with their own app UID can be blocked. System UIDs
  are never routed into the TUN, so the system resolver and strict
  Private DNS (DoT) validation traffic bypass the VPN untouched.
  (An earlier build listed every package with INTERNET permission,
  including shared-UID system packages; that routed system traffic
  into the blackhole and broke Private DNS — fixed in 1.1.0.)
- A blocked app doing its own DNS (UDP/TCP port 53 or 853) has those
  packets forwarded unchanged, on protected sockets, to the exact
  server it chose. Only its other traffic is refused.
- Trade-off: blocked apps can still resolve names (and could in
  theory tunnel over DNS), but they cannot transfer normal data.
  DNS-over-HTTPS (port 443) is indistinguishable from web traffic
  and is refused like other traffic; browsers then fall back to the
  system resolver, which is unaffected.

The INTERNET permission exists only for that DNS forwarding.
Nothing else is sent anywhere.

- Rust decision core + Kotlin shell, arm64, Android 10+
- Whitelist (e.g. WhatsApp) always gets internet
- Google Play services, launcher, default dialer/SMS are never
  blocked (foreground apps depend on them)
- Pinned notification shows only the name(s) of apps currently online
  (foreground + whitelist), updated on every switch
- Survives recents swipe / cache clear (foreground service,
  stopWithTask=false, restart on task removal, boot receiver);
  force-stop and OEM battery killers can still stop it — the setup
  screen guides battery exemption + Always-on VPN + auto-start.
  Clearing app storage resets settings (Android cannot prevent that)
- English / বাংলা UI
- Auto-restart after reboot (enable Always-on VPN for best results;
  do NOT enable "Block connections without VPN")

## Setup
1. Open the app, tap Turn ON.
2. Grant Usage access (to see which app is in front). Without it
   the guard pauses (fail-open) instead of blocking everything.
3. Accept the VPN consent dialog.
4. Optional: Settings → Network → VPN → Single Thread → Always-on VPN.

## Limitations
- Only one VPN can run at a time on Android.
- Non-whitelisted apps get notifications only when opened.
- Foreground detection polls every 1 s; battery cost is small but real.
- This is not complete network isolation: blocked apps' own DNS
  (port 53/853) is forwarded unchanged by design, so DNS-based
  tunnelling over those ports is theoretically possible. That is
  the accepted trade-off for never breaking the phone's DNS.
- The TCP DNS proxy is a small purpose-built proxy, not a full
  TCP stack: it reassembles the client stream in order (bounded
  reorder buffer), retransmits unacked server segments on
  duplicate ACK / timeout, and handles FIN/RST and port reuse,
  but has no window scaling, SACK, or congestion control.
  Long-lived DNS-over-TLS connections idle out after 30 s and
  reconnect, which DoT clients handle routinely.
- OEM background killers (e.g. ColorOS) and force-stop can still
  stop the guard; Always-on VPN + auto-start + battery exemption
  (setup screen) are the strongest available protection. Android
  10+ (minSdk 29), arm64 only.

## Build
Manual pipeline only — there is no Gradle build in this repo.
Requirements: JDK 17, Android SDK platform 34 + build-tools
34.0.0, NDK 26.3.11579264, kotlinc, cargo with the
aarch64-linux-android target, and the signing keystore
(`singlethread.keystore`, not in git) with
`SINGLETHREAD_KEYSTORE_PASSWORD` set. Tool paths default to
`~/tools` and `~/Android/sdk`; override with `JAVA_HOME`,
`ANDROID_HOME`, `KOTLINC`, `ANDROID_NDK_HOME`. Then:
`bash build-apk.sh` (aapt2 -> kotlinc incl. generated R.java ->
R8 -> zipalign -> apksigner v1+v2+v3, verified at the end).

Tests:
- Rust: `cd rust-core && cargo test --release`
- Packet engine (host JVM):
  `kotlinc app/src/main/java/com/nakib/singlethread/PacketEngine.kt tools/RustCoreStub.kt tools/PacketEngineTest.kt -include-runtime -d /tmp/pet.jar && java -jar /tmp/pet.jar`
- A GitHub Actions workflow (`.github/workflows/ci.yml`) is
  prepared in this repo to run both test suites and validate the
  build scripts, but it is NOT yet active on GitHub: the workflow
  file still needs to be uploaded there (the automation that
  pushes code here lacks workflows permission), so no CI runs on
  push yet. Until then, run the two test commands above locally.
