<div align="center">
  <img src="../extension/icons/icon128.png" alt="Genshin-Helper Icon" width="84" height="84" />
  <h1>Genshin-Helper — Android Port (WIP)</h1>
  <p><strong>Porting the 100% passive Pure-Rust Computer Vision core of <a href="https://github.com/tuanminh26596/Genshin-helper">Genshin-Helper</a> to Android (<code>arm64-v8a</code>)</strong></p>
  <p>
    <img src="https://img.shields.io/badge/platform-Android%20arm64--v8a%20(API%2029%2B)-22c55e?style=flat-square" alt="Android arm64-v8a API 29+" />
    <img src="https://img.shields.io/badge/status-WIP-f59e0b?style=flat-square" alt="WIP" />
    <a href="../LICENSE"><img src="https://img.shields.io/badge/license-MIT-22c55e?style=flat-square" alt="MIT License" /></a>
  </p>
  <p>
    <em>Upstream Windows PC documentation: <a href="../README.md">English</a> · <a href="../README.vi.md">Tiếng Việt</a> · <a href="../README.ja.md">日本語</a> · <a href="../README.ru.md">Русский</a></em>
  </p>
</div>

---

## 1. Goal of This Fork

This fork brings **Android (`arm64-v8a`, Android 10 / API 29+)** support to [tuanminh26596/Genshin-helper](https://github.com/tuanminh26596/Genshin-helper) by reusing the shared pure-Rust crates (`gh-core`, `gh-cv`, `gh-net`, headless `gh-hud`) through a thin JNI bridge (`gh-mobile`) and a native Kotlin shell (`mobile/android/`).

The core design rule stays unchanged: **100% Passive Computer Vision** — no root, no game memory reads/writes, no `AccessibilityService`, no simulated touch input, and no HoYoLAB cookie extraction.

---

## 2. Current Status

### Working
- **Embedded HoYoLAB Map (`Map` tab):** opens the official HoYoLAB Interactive Map inside Android `WebView`, communicating directly with Rust via `@JavascriptInterface` (`GHMobileBridge`, no localhost TCP server).
- **Live position tracking on the map:**
  - Passive screen capture via `MediaProjection` (crops only the top-left minimap region at ~15 Hz; drops to 2 Hz when the screen is off).
  - Automatic M-Map sync (~2 Hz) with underground floor detection (`floor_id`), orientation handling, and `DisplayCutout` safe-inset support.
- **Floating Mini-HUD & Live Radar:** draggable `SYSTEM_ALERT_WINDOW` pill + off-UI-thread Live Radar rendering real map tiles.
- **In-app dataset sync:** downloads HoYoLAB map datasets into the app's private sandbox directory.
- **Build & CI hygiene:** `scripts/build_android.ps1` applies `--remap-path-prefix` + runs `scripts/audit_release.py`, alongside the `android-verify` CI job.

### Known Issues (WIP)
- **Pin fetching/syncing from HoYoLAB is not working yet:** the WebView map loads and tracks live position, but fetching/syncing pins from HoYoLAB to the Mini-HUD and Radar is still broken and left for the next fix.
- **Mobile HUD layout calibration is incomplete:** `UiLayoutProfile::MobileTouch` currently reuses Desktop 1080p baseline anchors and still needs real-device screenshots across phone/tablet resolutions.

### Not Yet on Android (vs. Upstream Windows PC)
- AppSample & Kongying Tavern (temporarily locked to HoYoLAB only in v1).
- Route Center, Cross-Map Importer, Paimon.moe Wish Import, Low-RAM LAN UI, LAN Companion host, Liyue SFX audio cues, and localized UI strings for `MainActivity`.

---

## 3. Android Source Layout

| Component | Path | Purpose |
| --- | --- | --- |
| Rust Mobile Engine & JNI | `rust/crates/gh-mobile/` | Wraps `gh-core`/`gh-cv`/`gh-net`/`gh-hud` (2 `rayon` threads, 20-tile LRU, zero-copy `ByteBuffer` JNI) |
| Headless HUD Renderer | `rust/crates/gh-hud/` | `win32-host` feature gate decoupling Win32 so `HeadlessRadarRenderer` runs on Android |
| Capture Service | `mobile/android/.../CaptureForegroundService.kt` | `MediaProjection`, ~15 Hz minimap crop, ~2 Hz M-Map check, rotation resize, off-UI-thread Radar rendering |
| Floating Overlays | `mobile/android/.../FloatingOverlayController.kt` | Draggable Mini-HUD pill & Live Radar overlay |
| WebView Map Bridge | `mobile/android/.../WebMapController.kt` + `mobile_bridge_shim.js` | Loads HoYoLAB + unmodified `extension/` scripts (copied at build time), origin-gated `GHMobileBridge` |
| Main UI | `mobile/android/.../MainActivity.kt` | 2-tab `Control` \| `Map` screen, permissions, dataset sync, Xiaomi/HyperOS setup tip |
| APK Build Script | `scripts/build_android.ps1` | Cross-compiles `libgh_mobile.so` (`aarch64-linux-android`) + audit + Gradle `assembleDebug`/`assembleRelease` |

---

## 4. Building the APK (Windows)

Prerequisites: Rust (`aarch64-linux-android` target), JDK 17, Android SDK API 35 & NDK r27+, and an external `CARGO_TARGET_DIR` outside `rust/target/` (via `/.cargo/config.toml`).

```powershell
$env:ANDROID_HOME = 'E:\Android\Sdk'
powershell -NoProfile -ExecutionPolicy Bypass -File scripts/build_android.ps1
```

Output APK: `mobile/android/app/build/outputs/apk/debug/app-debug.apk` (pass `-Release` for a release build).

---

## 5. Installing & Testing on Android

1. Install `app-debug.apk` (via `adb install -r` or by copying it to your device).
2. *(Xiaomi / Redmi / POCO / HyperOS)* Tap **Open App Settings** inside the app → enable **Display pop-up windows while running in the background** and set **Battery → No restrictions**.
3. On the **Control** tab:
   - Tap **1. Grant Floating Overlay Permission**.
   - Tap **2. Download / Sync HoYoLAB Map Data** and wait for `READY`.
   - Tap **3. Start Tracking** → choose **Entire screen**.
4. Launch **Genshin Impact** to verify live tracking on the HUD/Radar and the **Map** tab.

---

## 6. Safety & Privacy

- **100% Passive CV:** uses only standard Android `MediaProjection` and `SYSTEM_ALERT_WINDOW` APIs; zero game memory access and zero synthetic input.
- **No telemetry & no cloud backup:** `android:allowBackup="false"`, `android:usesCleartextTraffic="false"`; screen frames are processed in RAM and discarded immediately.
- **HoYoLAB cookies stay inside `WebView`:** Rust never reads or extracts cookies or credentials.

---

## 7. License & Attribution

- Upstream project: [tuanminh26596/Genshin-helper](https://github.com/tuanminh26596/Genshin-helper) (MIT License).
- Third-party dependency licenses and HoYoverse IP disclaimers: see [THIRD_PARTY_NOTICES.md](../THIRD_PARTY_NOTICES.md) and [SECURITY.md](../SECURITY.md).
