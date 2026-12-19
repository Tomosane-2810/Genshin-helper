<div align="center">
  <img src="../extension/icons/icon128.png" alt="Genshin-Helper Icon" width="84" height="84" />
  <h1>Genshin-Helper — Android Port (WIP)</h1>
  <p><strong>Port lõi Computer Vision thụ động (Pure-Rust) của <a href="https://github.com/tuanminh26596/Genshin-helper">Genshin-Helper</a> sang Android (<code>arm64-v8a</code>)</strong></p>
  <p>
    <img src="https://img.shields.io/badge/platform-Android%20arm64--v8a%20(API%2029%2B)-22c55e?style=flat-square" alt="Android arm64-v8a API 29+" />
    <img src="https://img.shields.io/badge/status-WIP-f59e0b?style=flat-square" alt="WIP" />
    <a href="../LICENSE"><img src="https://img.shields.io/badge/license-MIT-22c55e?style=flat-square" alt="MIT License" /></a>
  </p>
  <p>
    <em>Tài liệu bản Windows PC gốc: <a href="../README.md">English</a> · <a href="../README.vi.md">Tiếng Việt</a> · <a href="../README.ja.md">日本語</a> · <a href="../README.ru.md">Русский</a></em>
  </p>
</div>

---

## 1. Mục tiêu của fork này

Dự án này là nhánh phát triển **bản Android (`arm64-v8a`, Android 10 / API 29+)** dựa trên mã nguồn Pure-Rust của [tuanminh26596/Genshin-helper](https://github.com/tuanminh26596/Genshin-helper), tái sử dụng trực tiếp các crate cốt lõi (`gh-core`, `gh-cv`, `gh-net`, `gh-hud` headless) thông qua lớp cầu nối JNI mỏng (`gh-mobile`) và ứng dụng Kotlin native (`mobile/android/`).

Nguyên tắc cốt lõi vẫn giữ nguyên: **100% Passive Computer Vision** — không root, không đọc/ghi bộ nhớ game, không `AccessibilityService`, không giả lập thao tác chạm, và không thu thập cookie HoYoLAB.

---

## 2. Trạng thái hiện tại

### Đã hoạt động
- **Bản đồ HoYoLAB tích hợp (tab `Map`):** mở trực tiếp HoYoLAB Interactive Map trong Android `WebView`, giao tiếp trực tiếp với Rust qua `@JavascriptInterface` (`GHMobileBridge`, không mở cổng localhost TCP).
- **Tracking vị trí live trên bản đồ:**
  - Chụp màn hình thụ động qua `MediaProjection` (chỉ cắt vùng minimap góc trên-trái ở ~15 Hz, tự hạ về 2 Hz khi tắt màn hình).
  - Đồng bộ tự động khi mở bản đồ lớn M-Map (~2 Hz), nhận diện tầng ngầm (`floor_id`), và tự thích ứng xoay màn hình / vùng tai thỏ (`DisplayCutout`).
- **Mini-HUD nổi & Live Radar nổi:** thanh điều khiển kéo thả tự do (`SYSTEM_ALERT_WINDOW`) + cửa sổ Live Radar vẽ tile bản đồ thật trên luồng nền (không chặn UI thread).
- **Tải dữ liệu bản đồ ngay trong app:** đồng bộ bộ dữ liệu bản đồ HoYoLAB vào sandbox riêng của ứng dụng.
- **Build & CI hygiene:** script `scripts/build_android.ps1` tự động `--remap-path-prefix` + kiểm tra rò rỉ đường dẫn cá nhân (`scripts/audit_release.py`), kèm job CI `android-verify`.

### Lỗi đang tồn tại (WIP)
- **Chưa lấy được danh sách pin từ HoYoLAB:** WebView đã mở được bản đồ và nhận vị trí tracking, nhưng luồng lấy/đồng bộ pin từ HoYoLAB sang Mini-HUD & Radar hiện vẫn lỗi (đang để theo dõi và sửa ở bước tiếp theo).
- **Chưa hiệu chuẩn đầy đủ tọa độ HUD cho mọi máy Android:** `UiLayoutProfile::MobileTouch` hiện tái sử dụng tạm anchor Desktop 1080p, cần ảnh chụp thực tế trên các độ phân giải điện thoại/tablet khác nhau để tinh chỉnh.

### Chưa có trên Android (so với bản Windows PC gốc)
- AppSample & Kongying Tavern (tạm khóa chỉ HoYoLAB ở v1).
- Route Center (tuyến farm), Cross-Map Importer, Paimon.moe Wish Import, Low-RAM LAN UI, LAN Companion phát sang máy khác, âm thanh Liyue SFX, và đa ngôn ngữ cho màn hình `Control`.

---

## 3. Cấu trúc mã nguồn Android

| Thành phần | Đường dẫn | Vai trò |
| --- | --- | --- |
| Rust Mobile Engine & JNI | `rust/crates/gh-mobile/` | Bọc `gh-core`/`gh-cv`/`gh-net`/`gh-hud` (2 luồng `rayon`, 20 tile LRU, zero-copy `ByteBuffer` JNI) |
| Headless HUD Renderer | `rust/crates/gh-hud/` | Feature `win32-host` tách rời Win32 để chạy `HeadlessRadarRenderer` trên Android |
| Service chụp màn hình | `mobile/android/.../CaptureForegroundService.kt` | `MediaProjection`, crop minimap ~15 Hz, M-Map ~2 Hz, xoay màn hình, render Radar ngoài UI thread |
| Overlay nổi | `mobile/android/.../FloatingOverlayController.kt` | Mini-HUD kéo thả & Live Radar nổi |
| Bản đồ WebView | `mobile/android/.../WebMapController.kt` + `mobile_bridge_shim.js` | Nạp HoYoLAB + script `extension/` nguyên bản (copy lúc build), khóa origin `GHMobileBridge` |
| Màn hình chính | `mobile/android/.../MainActivity.kt` | 2 tab `Control` \| `Map`, cấp quyền, sync data, gợi ý thiết lập Xiaomi/HyperOS |
| Script build APK | `scripts/build_android.ps1` | Cross-compile `libgh_mobile.so` (`aarch64-linux-android`) + audit + Gradle `assembleDebug`/`assembleRelease` |

---

## 4. Cách build APK (Windows)

Yêu cầu: Rust (`aarch64-linux-android` target), JDK 17, Android SDK API 35 & NDK r27+, và cấu hình `CARGO_TARGET_DIR` ngoài `rust/target/` (qua `/.cargo/config.toml`).

```powershell
$env:ANDROID_HOME = 'E:\Android\Sdk'
powershell -NoProfile -ExecutionPolicy Bypass -File scripts/build_android.ps1
```

APK đầu ra: `mobile/android/app/build/outputs/apk/debug/app-debug.apk` (thêm `-Release` để build bản release).

---

## 5. Cài đặt & chạy thử trên máy Android

1. Cài `app-debug.apk` (qua `adb install -r` hoặc copy sang máy).
2. *(Nếu dùng Xiaomi / Redmi / POCO / HyperOS)* Bấm **Open App Settings** trong app → bật **Display pop-up windows while running in the background** và đặt **Battery → No restrictions**.
3. Trong tab **Control**:
   - Bấm **1. Grant Floating Overlay Permission** để cấp quyền hiển thị trên ứng dụng khác.
   - Bấm **2. Download / Sync HoYoLAB Map Data** và đợi trạng thái `READY`.
   - Bấm **3. Start Tracking** → chọn **Toàn màn hình (Entire screen)**.
4. Mở **Genshin Impact** để xem tracking trực tiếp trên HUD/Radar và tab **Map**.

---

## 6. An toàn & Quyền riêng tư

- **100% Passive CV:** chỉ dùng `MediaProjection` + `SYSTEM_ALERT_WINDOW` chuẩn Android; không chạm bộ nhớ game, không giả lập input.
- **Không telemetry & không sao lưu cloud:** `android:allowBackup="false"`, `android:usesCleartextTraffic="false"`, ảnh chụp màn hình chỉ xử lý trên RAM và giải phóng ngay.
- **Cookie HoYoLAB ở nguyên trong WebView:** Rust không đọc hay trích xuất cookie/mật khẩu.

---

## 7. Bản quyền & Ghi công

- Dự án gốc: [tuanminh26596/Genshin-helper](https://github.com/tuanminh26596/Genshin-helper) (MIT License).
- Chi tiết giấy phép thư viện bên thứ 3 và miễn trừ IP HoYoverse: xem [THIRD_PARTY_NOTICES.md](../THIRD_PARTY_NOTICES.md) và [SECURITY.md](../SECURITY.md).
