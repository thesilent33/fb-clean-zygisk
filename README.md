# fb-clean-zygisk

[![Build & Release](https://github.com/thesilent33/fb-clean-zygisk/actions/workflows/build.yml/badge.svg)](https://github.com/thesilent33/fb-clean-zygisk/actions/workflows/build.yml)
[![Latest Release](https://img.shields.io/github/v/release/thesilent33/fb-clean-zygisk)](https://github.com/thesilent33/fb-clean-zygisk/releases/latest)
[![License: GPL v3](https://img.shields.io/badge/License-GPLv3-blue.svg)](LICENSE)

A clean, self-authored, auditable **Zygisk module** (works on **ReSukiSU / KernelSU + NeoZygisk** and **Magisk + Zygisk**, no Xposed/LSPosed required) that blocks ads and feed clutter inside the **unmodified official Meta Facebook APK** (`com.facebook.katana`, `arm64-v8a`, Android 13+).

> **Privacy & Scope Guarantee:** Strictly scoped to ad/feed filtering and local JSON configuration backup. Zero telemetry, zero remote servers, zero session/cookie/token access, zero clipboard monitoring, and zero third-party blobs.

---

## Features

### 13 Independent Ad & Feed Toggles
| Category | Toggle | Default (Basic Block) |
|---|---|---|
| **NewsFeed** | Sponsored Posts | On |
| **NewsFeed** | Promoted Posts | On |
| **NewsFeed** | Suggested Posts | On |
| **NewsFeed** | Affiliate Cards & Floating Ad Pills | On |
| **NewsFeed** | Reels in Feed | Off |
| **NewsFeed** | Stories in Feed | Off |
| **NewsFeed** | Top Stories Header (top tray) | Off |
| **NewsFeed** | Group Posts | Off |
| **NewsFeed** | People You May Know (PYMK) | Off |
| **Other Surfaces** | Marketplace Ads (`RelayFBNetwork_Marketplace*Ads`) | On |
| **Other Surfaces** | Profile / Page Sponsored Rows | On |
| **Other Surfaces** | Search Sponsored Results | On |
| **Other Surfaces** | Reels Viewer Ads & Ad Breaks | On |

### Additional Controls
- **Quick Presets:** One-tap **Basic Block** (8/13 ad toggles) and **Block All** (13/13 toggles).
- **Keyword Filter:** Case-insensitive comma-separated keyword matching with full Unicode / 4-byte emoji support.
- **In-App Settings Menu:** High-contrast dark `AlertDialog` (zero XML resources) triggered by **long-pressing the top-left `facebook` logo or any navigation tab**.
- **JSON Export / Import & Auto-Backup:** Exports to `Documents/FBClean/config.json` via permissionless Android 13+ `MediaStore` and auto-restores after clear-data/reinstall via the one-shot Zygisk Companion.
- **Root Manager Updates:** Supports in-app update notifications via `updateJson` in Magisk / KernelSU / ReSukiSU Manager.

---

## Requirements

- **Architecture:** `arm64-v8a`
- **Android Version:** Android 13+ (API 33+)
- **Root / Zygisk:** ReSukiSU / KernelSU + NeoZygisk (or ZygiskNext / ReZygisk), **or** Magisk + Zygisk
- **Target App:** Official Meta Facebook (`com.facebook.katana`) — verified on `590.1.0.55.111` (`versionCode 708120002`), with dynamic DexKit v3 target resolution for resilience across Facebook updates.

---

## Installation

1. Download **`fb-clean-zygisk-vX.Y.Z-arm64.zip`** from [**Releases**](https://github.com/thesilent33/fb-clean-zygisk/releases/latest) (and optionally verify against `SHA256SUMS.txt`).
2. Install official Meta Facebook (`com.facebook.katana`) and open it once until NewsFeed loads so Superpack/dextricks finishes unpacking secondary DEX files.
3. Make sure **`com.facebook.katana` is NOT in DenyList / exclusion list** in Magisk or NeoZygisk.
4. Flash the `.zip` module via your root manager — or directly via ADB:
   - **Magisk:**
     ```bash
     adb push fb-clean-zygisk-v1.1.0-arm64.zip /data/local/tmp/
     adb shell "su -c 'magisk --install-module /data/local/tmp/fb-clean-zygisk-v1.1.0-arm64.zip && rm -f /data/local/tmp/fb-clean-zygisk-v1.1.0-arm64.zip'"
     ```
   - **KernelSU / ReSukiSU:**
     ```bash
     adb push fb-clean-zygisk-v1.1.0-arm64.zip /data/local/tmp/
     adb shell "su -c 'ksud module install /data/local/tmp/fb-clean-zygisk-v1.1.0-arm64.zip && rm -f /data/local/tmp/fb-clean-zygisk-v1.1.0-arm64.zip'"
     ```
5. **Reboot** (or re-init temp root + NeoZygisk) to load `zygisk/arm64-v8a.so`.
6. Open Facebook and **long-press the `facebook` logo** (top-left) or **any navigation tab** to open the **FB Clean** settings dialog.

---

## Architecture & Security

- **Single self-contained `zygisk/arm64-v8a.so`:** Statically links `c++_static`, `LSPlant v6.4` (patched for Android 13+ GC & reflection safety), `Dobby 1.2` (absolute arm64 trampolines), isolated `DexKit 2.3.1` (`ld.lld -r` + `llvm-objcopy --localize-hidden`), and pinned `xz-embedded` (`ElfImg` `.gnu_debugdata` sorted-vector O(log N) resolver).
- **Strict ELF Binary Gates (enforced in CI):**
  - `DT_NEEDED` restricted strictly to `libc.so`, `libdl.so`, `liblog.so`, `libm.so`, `libz.so`.
  - Exported dynamic symbols restricted strictly to `zygisk_module_entry` and `zygisk_companion_entry`.
  - Built with `-D_FORTIFY_SOURCE=2`, `-fstack-protector-strong`, full `RELRO` + `BIND_NOW`, and non-executable stack.
- **Hardened Root Companion (`uid=0`):**
  - Verifies Zygote peer via `SO_PEERCRED` (`uid == 0`), supports multi-user / Work Profile paths (`uid / 100000`).
  - Validates `mod.dex` (`O_NOFOLLOW`, regular file, `uid == 0`, not group/world-writable, `dex\n` magic).
  - Uses `O_NOFOLLOW`, `O_DIRECTORY`, `O_CREAT | O_EXCL` per-PID temp files, `fchown`/`fchmod`/`fsync`, socket timeouts, and `MSG_NOSIGNAL`.
- **Pure-Java `assets/mod.dex`:** Zero Kotlin stdlib dependency, loaded via pinned `InMemoryDexClassLoader`, JNI registered via `RegisterNatives` with `jbyteArray` UTF-8 transport, race-free `CountDownLatch` `HookBox`, and a 256-slot weak identity decision cache.

### Diagnostics
```bash
adb logcat -s FBClean
# Optional verbose per-item diagnostics:
adb shell setprop log.tag.FBClean VERBOSE
```

---

## Building from Source

### Local Unit Tests (JDK 17 — no Android SDK required)
```bash
./gradlew :common:test
```

### Full ARM64 Module `.zip` & Release (GitHub Actions)
- Pushing to `main` runs unit tests, builds `fb-clean-zygisk-arm64.zip`, enforces all ELF binary security gates, and uploads the artifact.
- Pushing a version tag matching `module/module.prop` and `update.json` automatically builds and publishes a **GitHub Release** with `fb-clean-zygisk-<tag>-arm64.zip` and `SHA256SUMS.txt`:
  ```bash
  git tag -a v1.1.0 -m "Release v1.1.0"
  git push origin v1.1.0
  ```

---

## License & Third-Party Acknowledgments

Licensed under the **GNU General Public License v3.0 (GPL-3.0)** — see [LICENSE](LICENSE).

This project builds on top of the following open-source projects:
- [LSPlant](https://github.com/LSPosed/LSPlant) — LGPL-3.0
- [DexKit](https://github.com/LuckyPray/DexKit) — LGPL-3.0
- [Dobby](https://github.com/jmpews/Dobby) — Apache-2.0
- [xz-embedded](https://github.com/tukaani-project/xz-embedded) — 0BSD / Public Domain
- [Zygisk Module API v4](https://github.com/topjohnwu/zygisk-module-sample) — Public Domain / Unlicense

*Disclaimer: This project is an independent open-source educational/accessibility tool and is not affiliated with or endorsed by Meta Platforms, Inc.*
