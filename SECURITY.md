# Security & Privacy Architecture — ChessScreenAnalyzerAndroid

## 1. Zero-Network Privacy Posture

ChessScreenAnalyzerAndroid is strictly **100% offline-only** by manifest and design:

- **Zero Network Permissions:** Neither `android.permission.INTERNET` nor `android.permission.ACCESS_NETWORK_STATE` is declared anywhere in `app/src/main/AndroidManifest.xml` or any of the 8 library modules.
- **Backup Disabled:** `android:allowBackup="false"` prevents automatic cloud/ADB backup of local preferences or imported model paths.
- **Zero Telemetry / Analytics:** No crash-reporting SDKs, ad SDKs, or remote endpoints exist. Diagnostics stay inside the local in-app `LogConsoleSheet` and Android `Log.*` buffers.
- **On-Device Processing Only:** Screen frames captured via `MediaProjection` stay in RAM (`ByteBuffer` / `FloatBuffer` reused in-place), are processed locally by `libvision_prep.so` and ONNX Runtime, and are analyzed locally by `libstockfish.so`.

---

## 2. Android Permission Boundaries

| Permission / Capability | Module | Scope & Minimality Controls |
| :--- | :--- | :--- |
| `FOREGROUND_SERVICE` + `FOREGROUND_SERVICE_MEDIA_PROJECTION` | `:service:capture` | Explicit user system-dialog consent per session; persistent foreground notification; `CaptureForegroundService` is `android:exported="false"`. |
| `SYSTEM_ALERT_WINDOW` | `:service:overlay` | Non-touchable (`FLAG_NOT_TOUCHABLE`) board overlay + compact HUD pill; auto-hidden when `MainActivity` is in foreground. |
| `BIND_ACCESSIBILITY_SERVICE` (Opt-in) | `:service:autoclick` | Protected by system `BIND_ACCESSIBILITY_SERVICE` permission. `chess_accessibility_config.xml` sets `android:canPerformGestures="true"` and **`android:canRetrieveWindowContent="false"`**—zero UI hierarchy or text scraping. |
| `REQUEST_IGNORE_BATTERY_OPTIMIZATIONS`, `POST_NOTIFICATIONS`, `VIBRATE` | `:app` / `:service:capture` | Foreground service stability, status notification, and tactile auto-disarm alerts. |

---

## 3. OS-Level Security Mechanisms Encountered & Respected

1. **`FLAG_SECURE` & Vendor Screen Security (`OplusScreenSecurityMask`):**
   - The app never attempts to bypass `FLAG_SECURE`. When a protected window (e.g., native `RealGameActivity` or `CustomTabActivity`) blocks `SurfaceFlinger` capture, `VisionPreprocessor` and `FlagSecureProbeOverlay` detect the blank/masked frame and display a clear `CAPTURE_BLOCKED_STATUS` notice instead of silently failing.
2. **Android 12–16 Tapjacking Mitigation (`BLOCK_UNTRUSTED_TOUCHES`):**
   - Android `InputDispatcher` drops touches through non-trusted overlays whose cumulative obscuring opacity exceeds `0.80` (`maximumObscuringOpacityForTouch`).
   - `BoardOverlayView` renders in a single hardware-accelerated `onDraw()` pass (eliminating double-counted `SurfaceView` opacity `0.95 > 0.80`), uses trusted `TYPE_ACCESSIBILITY_OVERLAY` when Accessibility is active, and clamps `TYPE_APPLICATION_OVERLAY` via `OverlayTouchSafety` (`<= 0.78f`, cropped to board bounds).
3. **Android 13–16 Restricted Settings & OEM Endpoint Guards:**
   - Android's sideload Restricted Settings gate, Samsung **Auto Blocker**, and ColorOS **Phone Manager** protections are documented transparently in `OnboardingWizardScreen` (`OemGuidanceProvider`) so users understand and authorize permissions through official OS settings rather than workarounds.

---

## 4. Native & Build Hardening

- **16 KB (`0x4000`) ELF Alignment:** All 7 `arm64-v8a` `.so` libraries pass `llvm-readelf -l` (`Align 0x4000`) and `zipalign -c -P 16 -v 4` for Android 15/16/17+ memory page compatibility.
- **Orphan-Free Child Process Reaping:** `libsf_reap_wrapper.so` invokes `prctl(PR_SET_PDEATHSIG, SIGKILL)` with a `getppid()` race check before `execv()` so `libstockfish.so` cannot linger as an orphaned process if the app is force-killed.
- **R8 Full-Mode Minification & Signing:** Release APKs enable `isMinifyEnabled = true`, `isShrinkResources = true`, v2+v3 APK signing (`enableV1Signing = false`), and strict keep rules in `app/proguard-rules.pro`.

---

## 5. Repository & Keystore Hygiene

- Release keystores (`keystore/`, `*.jks`, `*.keystore`, `*.p12`, `*.pfx`) and `local.properties` signing credentials are strictly excluded in `.gitignore` and never committed.
- Large binary weights (`*.onnx`, `*.nnue`, `libstockfish.so`, `libsf_reap_wrapper.so`) are excluded from Git and reproduced deterministically via `scripts/build_stockfish_android.ps1` and `scripts/quantize_models.py`.
- This is a **private portfolio and engineering showcase repository**. Report any security observations directly to the repository owner (`hamidaliyev091`).
