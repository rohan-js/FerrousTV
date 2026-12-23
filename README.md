# FerrousTV

[![Release](https://img.shields.io/github/v/release/rohan-js/FerrousTV?style=flat-square&color=00A884)](https://github.com/rohan-js/FerrousTV/releases/latest)
[![Build](https://github.com/rohan-js/FerrousTV/actions/workflows/android-tv.yml/badge.svg)](https://github.com/rohan-js/FerrousTV/actions/workflows/android-tv.yml)
[![License: MIT](https://img.shields.io/badge/License-MIT-blue.svg?style=flat-square)](LICENSE)
[![Android TV](https://img.shields.io/badge/Android%20TV-API%2026%2B-3DDC84?style=flat-square)](https://github.com/rohan-js/FerrousTV/releases/latest)

**WhatsApp for Android TV, native and fast.**

**[Download `armeabi-v7a` (32-bit TVs)](https://github.com/rohan-js/FerrousTV/releases/download/v0.1.0/app-armeabi-v7a-release.apk)** · **[Download `arm64-v8a` (64-bit TVs)](https://github.com/rohan-js/FerrousTV/releases/download/v0.1.0/app-arm64-v8a-release.apk)** · **[All Releases](https://github.com/rohan-js/FerrousTV/releases)**

WhatsApp makes no app for Android TV or Google TV. Most workarounds wrap WhatsApp Web inside a heavy browser or WebView that chokes low-memory TVs. **FerrousTV** (`dev.ferroustv.app`) speaks WhatsApp's linked-device protocol directly in Rust and renders a native, D-pad-first living-room interface in Kotlin Android Views — with **zero browser engine**.

Link your phone once with a QR code or 8-digit pairing code, and your chats are on your TV.

- **Idle memory on real hardware:** **`39.97 MB` total PSS** on a 991 MB **Xiaomi MiTV4I** (`0` WebViews)
- **Compact signed APKs:** **`11.51 MB`** (`armeabi-v7a`) · **`16.49 MB`** (`arm64-v8a`)
- **Zero browser engine:** No WebView, no Chromium, no Electron
- **Encrypted local archive:** SQLCipher AES-256 archive database with hardware-backed Android Keystore (`insideSecureHardware=true`)
- **16 KB page-size ready:** Verified 16 KB ELF `LOAD` and APK zip alignment in CI

---

## Chat without a browser running underneath

A browser tab or WebView easily consumes hundreds of megabytes — often more than a budget smart TV can spare. FerrousTV links directly over `whatsapp-rust` with a lean 2-worker Tokio runtime and native Android `RecyclerView` screens:

| Metric | Verified Result (Xiaomi MiTV4I, 991 MB RAM, Android 9, `armeabi-v7a`) |
| --- | --- |
| Total RAM PSS (idle) | **`39.97 MB`** (`40,933 KB` — `9.27 MB` Native Heap, `3.65 MB` Java Heap) |
| Swap PSS | **`104 KB`** |
| WebViews | **`0`** |
| Release APK (`armeabi-v7a`) | **`11.51 MB`** (`12,068,242` bytes) |
| Release APK (`arm64-v8a`) | **`16.49 MB`** (`17,292,792` bytes) |
| Keystore hardware backing | **`insideSecureHardware=true`** (Android TEE) |
| Opus voice decoder | **`OMX.google.opus.decoder`** (`audio/opus`, native platform codec) |
| Page alignment | 16 KB ELF `LOAD` & APK zip alignment verified in CI |

---

## What works on your TV

- **Link your phone:** Pair from the couch via a high-contrast QR code (4-module quiet zone) or 8-digit phone-number pairing code over Happy Eyeballs (IPv4/IPv6).
- **D-pad first:** Full split-pane Chats and timeline built for TV remotes, with focus memory, on-screen D-pad keyboard, quick replies, emoji/sticker drawer, and message action overlay.
- **Formatting & replies:** Bold, italic, strikethrough, inline code, replies, edits, reactions, stars, pins, and unread filters.
- **Media on your terms:** Auto-download is **off by default**. Photos, videos, stickers, documents, and voice notes download only when you select them. Documents open via `FileProvider` `ACTION_VIEW`.
- **Voice notes:** Play WhatsApp `.ogg` Opus voice notes natively with mini playback bar and speed control.
- **Updates & channels:** `@newsletter` channels live in **Updates → Channels** (separate from your chats), and `status@broadcast` respects 24-hour expiry.
- **Your history stays on your TV:** Messages, search index (FTS5), and metadata live in a SQLCipher-encrypted `archive.db` unlocked via an Android Keystore-wrapped key. (`session.db` is owned by `whatsapp-rust`'s `SqliteStore` inside Android's private `0o600` app sandbox with backups disabled.)
- **Privacy locks:** Optional non-bypassable whole-app PIN lock (PBKDF2-HMAC-SHA256) and locked chats.
- **Light & dark themes:** OLED-friendly dark theme and clean light theme.

---

## What FerrousTV will never add

- **A browser engine** — nothing to load or update except the app itself.
- **Telemetry or a FerrousTV account** — nothing sits between your TV and WhatsApp.
- **Bots, automation, or bulk sending** — `PresencePolicy::Manual` is enforced so the app stays a client you use by hand.
- **Automatic background media downloads** — media fetches only on explicit click by default.

---

## Is it safe for my account?

FerrousTV is unofficial. It links like WhatsApp Web using `whatsapp-rust`, sends normal receipts, enforces `PresencePolicy::Manual`, and never sends anything on its own. WhatsApp may still restrict accounts that use unofficial clients — use it responsibly and by hand.

**Not yet:** outbound media/voice uploads, status posting, communities, screen sharing, and creating call links.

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

1. `cargo test -p ferroustv-core`
2. `wacore-libsignal` license header check
3. Dual-ABI `cargo-ndk` builds (`armeabi-v7a` and `arm64-v8a`)
4. 16 KB ELF `LOAD` alignment check (`llvm-objdump`)
5. Signed Gradle R8 release builds (`assembleRelease`)
6. 16 KB APK zip alignment check (`zipalign -c -P 16`)

### Persistent release signing

Run [`scripts/setup-signing.ps1`](scripts/setup-signing.ps1) once on Windows to generate a local gitignored `ferroustv-release.jks` and upload `ANDROID_KEYSTORE_BASE64`, `ANDROID_KEYSTORE_PASSWORD`, `ANDROID_KEY_ALIAS`, and `ANDROID_KEY_PASSWORD` to GitHub Secrets. Back up your `.jks` file and password offline.

---

## Credits & disclaimer

Inspired by [ZapFast](https://github.com/crmne/zapfast) and powered by [`oxidezap/whatsapp-rust`](https://github.com/oxidezap/whatsapp-rust).

FerrousTV is an independent, unofficial project and is not affiliated with, endorsed by, or sponsored by WhatsApp LLC or Meta Platforms, Inc. WhatsApp is a trademark of WhatsApp LLC.

Licensed under the [MIT License](LICENSE).
