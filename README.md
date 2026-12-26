# fb-clean-zygisk

Clean, self-authored, auditable **Zygisk module** (ReSukiSU + NeoZygisk, without Xposed/LSPosed) for official Meta Facebook `com.facebook.katana` (`590.1.0.55.111`, `versionCode 708120002`, `arm64-v8a`, Android 13+).

## Architecture Highlights
- **Single self-contained `zygisk/arm64-v8a.so`**: statically links `c++_static`, `dobby::dobby`, `lsplant_static` (v6.4), `dexkit_static` (2.3.1), and `xz-embedded` (`ElfImg` `.gnu_debugdata` resolver). Only exports `zygisk_module_entry` and `zygisk_companion_entry`.
- **Pure Java `assets/mod.dex`**: zero Kotlin stdlib dependency, loaded via `InMemoryDexClassLoader`, JNI registered via `RegisterNatives`.
- **Post-Superpack 3-source DEX discovery**: hooks **after** `Instrumentation.callApplicationOnCreate` and discovers `base.apk`, custom `MultiDexClassLoader` fields, and `dextricks` unpacked DEX files under `dataDir`, caching resolved descriptors per `versionCode`.
- **Zero-leak config backup/restore**: one-shot `preAppSpecialize` root Companion sync (`/data/media/0/Documents/FBClean/config.json` + `/data/adb/modules/fb_clean_zygisk/config.json`, FD closed immediately before specialize) combined with permissionless Android 13+ `MediaStore.Files` writes on Save/Export.

## Building

### Local Unit Tests (Windows / JDK 17 — no Android SDK required)
```powershell
.\gradlew.bat :common:test
```

### Full ARM64 Module `.zip` via GitHub Actions CI
1. Push this directory to a GitHub repository (public or private).
2. Open **Actions** $\rightarrow$ **Build fb-clean-zygisk (arm64-v8a)** $\rightarrow$ download artifact **`fb-clean-zygisk-arm64.zip`**.

## Phase 1 On-Device Smoke Test (ReSukiSU + NeoZygisk)
1. Install official Meta Facebook `590.1.0.55.111` (`708120002`) `arm64-v8a` and open it once until NewsFeed loads so Superpack DEXes unpack.
2. Make sure `com.facebook.katana` is **NOT** in NeoZygisk DenyList / exclusion list.
3. Flash `fb-clean-zygisk-arm64.zip` in ReSukiSU Manager and re-init temp root + NeoZygisk.
4. Capture diagnostic logs while launching Facebook:
   ```powershell
   adb logcat -s FBClean
   ```
5. Long-press any navigation tab in Facebook to open the **FB Clean** menu (13 toggles, Basic/Block All presets, Keyword Filter, Export/Import JSON).
