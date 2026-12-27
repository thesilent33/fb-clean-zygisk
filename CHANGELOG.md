# Changelog

## [v1.1.0] - 2026-12-27

### Performance
- **256-slot lock-free weak identity cache (`AtomicReferenceArray`)** in `AdFilterHooks`: O(1) ~15 ns lookup on repeated feed snapshot reads, auto-invalidated on config save (`ConfigStore.getGeneration()`).
- **Zero main-thread debug-tree serialization:** `TreeJNI.toExpensiveHumanReadableDebugString()` runs only at ingestion boundaries and never on UI-thread read snapshots.
- **Asynchronous config persistence:** `ConfigStore.save()` offloads `fsync()` and Android 13+ `MediaStore` backup writes to a dedicated `fbclean-io` background executor (`saveSync()` used before process restart).
- **Zero-allocation hot-path matching & caching:** `regionMatches`-based case-insensitive filtering in `FeedFilterEngine`, pre-lowercased keywords in `ModConfig`, cached Reels story `Field` reflection, single-pass DEX discovery, and `O(log N)` sorted-vector symbol lookup in `ElfImg` (reducing `LSPlant::Init` from ~13 ms to ~1 ms).

### Security & Hardening
- **Root Companion hardening (`uid=0`):** `SO_PEERCRED` peer UID verification, multi-user / Work Profile path support (`uid / 100000`), `O_NOFOLLOW` + `O_DIRECTORY` + `fchown`/`fchmod` anti-symlink/anti-TOCTOU file operations, `mod.dex` ownership/mode/DEX-magic validation, and honoring `"auto_backup": false`.
- **JSON parser bounds:** strict 256 KB max payload, depth limit (`<= 16`), and keyword count/length limits (`<= 200` entries, `<= 128` chars) in `ConfigCodec`.
- **Native binary & supply-chain hardening:** pinned `xz-embedded` commit SHA, `-D_FORTIFY_SOURCE=2 -fstack-protector-strong -Wl,-z,relro,-z,now -Wl,-z,noexecstack`, and strict CI verification gate on `DT_NEEDED`, exported symbols, and ELF security headers.

### Reliability & Stability
- **Dynamic DexKit v3 resolution:** resolves all obfuscated Facebook feed, Profile, Reels, ad-break, affiliate footer, and floating CTA targets via literal string anchors and structural reflection (22/22 hooks resolved dynamically via DexKit in ~1.27 s on first scan, cached per `versionCode`).
- **Persistent `Window.Callback` long-press trigger:** resilient to Facebook navbar/Litho view re-binding and automatic callback re-wrap on resume.
- **Concurrency & JNI safety:** `CountDownLatch` startup race fix in `NativeBridge.HookBox`, clean `InvocationTargetException` unwrapping via `NativeBridge.invokeBackup()`, `jbyteArray` UTF-8 transport for restored config & DexKit results (preventing ART `NewStringUTF` crashes on 4-byte emojis), socket timeouts, and `MSG_NOSIGNAL`.
- **Independent `Top Stories Header` toggle:** distinguishes top-of-feed Stories tray (`index <= 1`) from inline Stories cards in NewsFeed.

## [v1.0.0] - 2026-12-26

- Initial auditable Zygisk module (`arm64-v8a`, Android 13+) for official Meta Facebook (`com.facebook.katana`).
- Self-contained native engine (`LSPlant v6.4` with Android 13+ GC patches, static `Dobby 1.2`, isolated static `DexKit 2.3.1`, `xz-embedded` MiniDebugInfo resolver).
- Pure-Java `mod.dex` with 13 independent ad & feed toggles, Basic/Block All presets, Keyword Filter, high-contrast in-app settings dialog, and JSON Export/Import/Auto-Backup.
