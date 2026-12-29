# FerrousTV

[![Release](https://img.shields.io/github/v/release/rohan-js/FerrousTV?style=flat-square&color=00A884)](https://github.com/rohan-js/FerrousTV/releases/latest)
[![Build](https://github.com/rohan-js/FerrousTV/actions/workflows/android-tv.yml/badge.svg)](https://github.com/rohan-js/FerrousTV/actions/workflows/android-tv.yml)
[![License: MIT](https://img.shields.io/badge/License-MIT-blue.svg?style=flat-square)](LICENSE)
[![Android TV](https://img.shields.io/badge/Android%20TV-API%2026%2B-3DDC84?style=flat-square)](https://github.com/rohan-js/FerrousTV/releases/latest)
[![Sponsor](https://img.shields.io/badge/Sponsor-GitHub%20Sponsors-EA4AAA?style=flat-square&logo=githubsponsors&logoColor=white)](https://github.com/sponsors/rohan-js)
[![Buy Me a Coffee](https://img.shields.io/badge/Buy%20Me%20a%20Coffee-rohanjs-FFDD00?style=flat-square&logo=buymeacoffee&logoColor=black)](https://buymeacoffee.com/rohanjs)
[![Ko-fi](https://img.shields.io/badge/Ko--fi-rohanjs-FF5E5B?style=flat-square&logo=kofi&logoColor=white)](https://ko-fi.com/rohanjs)

**WhatsApp for Android TV, native and fast.**

**[Download `armeabi-v7a` (32-bit TVs)](https://github.com/rohan-js/FerrousTV/releases/download/v0.3.0/app-armeabi-v7a-release.apk)** · **[Download `arm64-v8a` (64-bit TVs)](https://github.com/rohan-js/FerrousTV/releases/download/v0.3.0/app-arm64-v8a-release.apk)** · **[All Releases](https://github.com/rohan-js/FerrousTV/releases)**

<p align="center">
  <img src="docs/media/hero-banner.png" alt="FerrousTV — WhatsApp for Android TV" width="100%" />
</p>

WhatsApp makes no app for Android TV or Google TV. Most workarounds wrap WhatsApp Web inside a heavy browser or WebView that chokes low-memory TVs. **FerrousTV** (`dev.ferroustv.app`) speaks WhatsApp's linked-device protocol directly in Rust and renders a native, D-pad-first living-room interface in Kotlin Android Views — with **zero browser engine**.

Link your phone once with a QR code or 8-digit pairing code, and your chats are on your TV.

- **Idle memory on real hardware:** **`39.97 MB` total PSS** on a 991 MB **Xiaomi MiTV4I** (`0` WebViews)
- **Compact signed APKs (`v0.3.0`):** **`16.52 MB`** (`armeabi-v7a`) · **`23.52 MB`** (`arm64-v8a`)
- **Zero browser engine:** No WebView, no Chromium, no Electron
- **Encrypted local archive:** SQLCipher AES-256 archive database with hardware-backed Android Keystore (`insideSecureHardware=true`)
- **16 KB page-size ready:** Verified 16 KB ELF `LOAD` and APK zip alignment in CI

---

## See it on the big screen

<p align="center">
  <img src="docs/media/hero-loop.webp" alt="FerrousTV Animated Preview" width="100%" />
</p>

<p align="center">
  <img src="docs/media/living-room.png" alt="FerrousTV in a living room OLED TV" width="100%" />
</p>

| Updates (Statuses & Channels) | Calls & Privacy |
| :---: | :---: |
| ![Updates: Statuses and Channels](docs/media/updates.png) | ![Calls and Privacy](docs/media/calls.png) |
| **Built for the TV Remote** | **OLED Dark & Daylight Light** |
| ![D-pad Keyboard, Emoji Drawer, and Message Actions](docs/media/remote.png) | ![Dark vs Light Themes](docs/media/themes.png) |

<p align="center">
  <img src="docs/media/bento-specs.png" alt="FerrousTV Verified Hardware Specs" width="100%" />
</p>

---

## Chat without a browser running underneath

A browser tab or WebView easily consumes hundreds of megabytes — often more than a budget smart TV can spare. FerrousTV links directly over `whatsapp-rust` with a lean 2-worker Tokio runtime and native Android `RecyclerView` screens:

| Metric | Verified Result (Xiaomi MiTV4I, 991 MB RAM, Android 9, `armeabi-v7a`) |
| --- | --- |
| Total RAM PSS (`v0.3.0` active sync) | **`63.07 MB`** (`19.87 MB` Native Heap, `6.32 MB` Dalvik Heap; `v0.1.0` idle baseline: `39.97 MB`) |
| Swap PSS | **`108 KB`** |
| WebViews | **`0`** |
| Release APK (`armeabi-v7a`, `v0.3.0`) | **`16.52 MB`** (`17,319,905` bytes) |
| Release APK (`arm64-v8a`, `v0.3.0`) | **`23.52 MB`** (`24,664,391` bytes) |
| Keystore hardware backing | **`insideSecureHardware=true`** (Android TEE) |
| Opus voice decoder | **`OMX.google.opus.decoder`** (`audio/opus`, native platform codec) |
| Page alignment | 16 KB ELF `LOAD` & APK zip alignment verified in CI |

---

## What works on your TV

- **Link your phone:** Pair from the couch via a high-contrast QR code (4-module quiet zone) or 8-digit phone-number pairing code over Happy Eyeballs (IPv4/IPv6).
- **Real group names & contacts:** Fetches participating group subjects immediately on connect, runs paced metadata backfills with LID↔PN harvesting, formats unsaved phone numbers in international E.164 (`phonenumber`), and recovers saved contact names and starred messages automatically via one-time app-state snapshots.
- **D-pad first:** Split-pane Chats, Calls, Updates, Starred, and Settings built for 720p/1080p/4K TV remotes — with focus memory, themed 10-foot dialogs, clipped scroll containers, on-screen D-pad keyboard positioned above the composer, quick replies, and emoji drawer (all 8 columns visible).
- **Formatting & message actions:** Bold, italic, strikethrough, inline code, quoted replies, edits, reactions with real counts, stars, pins, revoke, delete-for-me, forward, typing state, and unread/group/favorite/starred filters.
- **Avatars & inline thumbnails:** Circular preview avatars for contacts, groups, and `@newsletter` channels (stale-while-revalidate, 429-paced, capped LRU disk cache) plus inline thumbnails in timelines and status cards.
- **Media on your terms:** Auto-download is **off by default**. Photos, videos, stickers, documents, and voice notes download only when you select them (with per-MIME size caps and abortable cancellation). Documents open via `FileProvider` `ACTION_VIEW`.
- **Voice notes:** Play WhatsApp `.ogg` Opus voice notes natively with mini playback bar (`-10s`/`+10s` seek, speed control) and 64-bar RMS waveforms.
- **Updates & channels:** `status@broadcast` uses a dedicated `statuses` table with canonicalized sender names, sender grouping, dynamic segmented progress bars, 24-hour expiry, and `ReadSelf`/`PlayedSelf` sync. `@newsletter` channels populate under **Updates → Channels** with real logos, mute state, read-only message loading, and mute/leave controls.
- **Your history stays on your TV:** Messages, rowid-keyed FTS5 search index (`messages_fts_map`), and metadata live in a SQLCipher-encrypted `archive.db` unlocked via an Android Keystore-wrapped key, with declarative in-place migrations across upgrades. (`session.db` is owned by `whatsapp-rust`'s `SqliteStore` inside Android's private `0o600` app sandbox with backups disabled.)
- **Privacy locks:** Optional non-bypassable whole-app PIN lock (PBKDF2-HMAC-SHA256) and locked chats.
- **Light & dark themes:** OLED-friendly dark theme and crisp high-contrast light theme.

---

## What FerrousTV will never add

- **A browser engine** — nothing to load or update except the app itself.
- **Telemetry or a FerrousTV account** — nothing sits between your TV and WhatsApp.
- **Bots, automation, or bulk sending** — `PresencePolicy::Manual` is enforced so the app stays a client you use by hand.
- **Automatic background media downloads** — media fetches only on explicit click by default.

---

## Is it safe for my account?

FerrousTV is unofficial. It links like WhatsApp Web using `whatsapp-rust`, sends normal receipts, enforces `PresencePolicy::Manual`, and never sends anything on its own. WhatsApp may still restrict accounts that use unofficial clients — use it responsibly and by hand.

**Not yet:** live VoIP audio/video calls, outbound media/voice uploads, status posting, sticker packs, screen sharing, and creating call links.

---

## Which APK should I pick?

| APK File | Best For |
| --- | --- |
| `app-armeabi-v7a-release.apk` | Most 32-bit Android TV / Google TV sticks & boxes (Xiaomi MiTV4I, Mi Box, Chromecast HD/4K, Onn 4K) |
| `app-arm64-v8a-release.apk` | 64-bit Android TV devices (NVIDIA Shield TV, newer 64-bit boxes/TVs) |

Unsure which ABI your TV uses?

```bash
adb shell getprop ro.product.cpu.abi
```

If it prints `arm64-v8a`, pick the `arm64-v8a` APK. Otherwise, pick `armeabi-v7a`.

---

## Install & upgrade over ADB

Always use `adb install -r` to upgrade in place so your linked WhatsApp session stays saved:

```bash
adb connect <TV_IP>:5555
adb -s <TV_IP>:5555 install -r app-armeabi-v7a-release.apk
```

---

## Cloud builds (GitHub Actions)

No local Rust, Android NDK, or Gradle setup is required. Every push to `main` (and manual **Run workflow**) runs:

1. `cargo clippy -p ferroustv-core --tests -- -W clippy::all`
2. `cargo test -p ferroustv-core` (`79/79` passing)
3. Strict `whatsapp-rust` pin (`5c78c7d9125a96c454a8060cf998a66edfaf90db`) & SPDX license gate
4. Dual-ABI `cargo-ndk` builds (`armeabi-v7a` and `arm64-v8a`, cached NDK with retry)
5. 16 KB ELF `LOAD` alignment check (`llvm-objdump`)
6. Required release keystore signing & R8 release builds (`assembleRelease`)
7. 16 KB APK zip alignment check (`zipalign -c -P 16`)

### Persistent release signing

Run [`scripts/setup-signing.ps1`](scripts/setup-signing.ps1) once on Windows to generate a local gitignored `ferroustv-release.jks` and upload `ANDROID_KEYSTORE_BASE64`, `ANDROID_KEYSTORE_PASSWORD`, `ANDROID_KEY_ALIAS`, and `ANDROID_KEY_PASSWORD` to GitHub Secrets. Back up your `.jks` file and password offline.

---

## Support FerrousTV

<div align="center">

### Keep FerrousTV free, open-source, and ad-free

Building a native Rust + Kotlin WhatsApp client for Android TV takes real hardware testing, debugging, and late nights. If FerrousTV saves your living room from sluggish WebViews, consider buying me a coffee or sponsoring future releases:

<br />

<a href="https://github.com/sponsors/rohan-js">
  <img src="https://img.shields.io/badge/GitHub%20Sponsors-Support-EA4AAA?style=for-the-badge&logo=githubsponsors&logoColor=white" alt="Sponsor on GitHub" height="38" />
</a>
&nbsp;&nbsp;
<a href="https://buymeacoffee.com/rohanjs">
  <img src="https://img.shields.io/badge/Buy%20Me%20a%20Coffee-rohanjs-FFDD00?style=for-the-badge&logo=buymeacoffee&logoColor=000000" alt="Buy Me a Coffee" height="38" />
</a>
&nbsp;&nbsp;
<a href="https://ko-fi.com/rohanjs">
  <img src="https://img.shields.io/badge/Ko--fi-rohanjs-FF5E5B?style=for-the-badge&logo=kofi&logoColor=white" alt="Support on Ko-fi" height="38" />
</a>

<br />

<sub>**Prefer free ways to help?** &nbsp;·&nbsp; ⭐ <a href="https://github.com/rohan-js/FerrousTV/stargazers">Star this repo</a> &nbsp;·&nbsp; 🐞 <a href="https://github.com/rohan-js/FerrousTV/issues">Report bugs or request features</a> &nbsp;·&nbsp; 📣 Share FerrousTV with another Android TV owner</sub>

</div>

---

## Credits & disclaimer

Inspired by [ZapFast](https://github.com/crmne/zapfast) and powered by [`oxidezap/whatsapp-rust`](https://github.com/oxidezap/whatsapp-rust).

FerrousTV is an independent, unofficial project and is not affiliated with, endorsed by, or sponsored by WhatsApp LLC or Meta Platforms, Inc. WhatsApp is a trademark of WhatsApp LLC.

Licensed under the [MIT License](LICENSE).
