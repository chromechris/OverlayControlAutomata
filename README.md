# OverlayControlAutomata

An Android floating overlay automation app with **100% on-device screenshot visual learning** (no `INTERNET` permission).

Installs **side-by-side** alongside the original `OverlayControlAndroid` app using package ID `com.overlaycontrol.automata`.

---

## Direct APK Downloads (Android)

You can download and install directly from the repository `apk/` folder (also included when you use **Code → Download ZIP**) or from **GitHub Releases**:

### From Repository (`apk/` folder on `main`)
- **Recommended (Release APK, ~1.67 MB, R8-minified):** [apk/OverlayControlAutomata-v1.0.0-release.apk](apk/OverlayControlAutomata-v1.0.0-release.apk)
- **Debug APK (~5.97 MB):** [apk/OverlayControlAutomata-v1.0.0-debug.apk](apk/OverlayControlAutomata-v1.0.0-debug.apk)

### From GitHub Releases (`v1.0.0`)
- **Release Page:** [OverlayControlAutomata v1.0.0](https://github.com/chromechris/OverlayControlAutomata/releases/tag/v1.0.0)
- **Release APK (recommended):** [OverlayControlAutomata-v1.0.0-release.apk](https://github.com/chromechris/OverlayControlAutomata/releases/download/v1.0.0/OverlayControlAutomata-v1.0.0-release.apk) (1,748,240 bytes)
- **Debug APK:** [OverlayControlAutomata-v1.0.0-debug.apk](https://github.com/chromechris/OverlayControlAutomata/releases/download/v1.0.0/OverlayControlAutomata-v1.0.0-debug.apk) (6,256,766 bytes)
- **Release AAB (Play Console bundle):** [OverlayControlAutomata-v1.0.0-release.aab](https://github.com/chromechris/OverlayControlAutomata/releases/download/v1.0.0/OverlayControlAutomata-v1.0.0-release.aab) (2,554,446 bytes)

> **Android Browser Note:** This repository is currently **public**, so direct links work immediately. If you ever switch the repository to **private**, make sure you stay signed into GitHub in your Android browser when downloading from `apk/` or Releases.

---

## Quick Setup on Android

1. Download and install `OverlayControlAutomata-v1.0.0-release.apk` (allow installing from your browser/files app if prompted).
2. Open **OverlayControlAutomata** and complete the setup checklist:
   - **Draw Over Other Apps**
   - **OverlayControlAutomata Tap Service** in Accessibility Settings
   - **Notifications** (Android 13+)
3. Tap **START OVERLAY**, open any app, tap the **📸** button on the floating pill (or **📸 Capture / Gallery** inside the app), box a button or slider, pick **Tap / Double-Tap / Long-Press / Slide**, tune match mode if needed, and save.
4. Use **+ State** to teach additional visual states of the same button, or **✗ Not This** to reject false positives.

---

## Key Features

- **Screenshot Visual Learning (`VisualTemplateMatcher`):**
  - Combines blurred Sobel edge NCC, zero-mean grayscale NCC, and a 36-bin HSV color histogram.
  - **Match styles:** `Shape + Color`, `Shape Only` (color/theme/dark↔light shifts), and `Strict`.
  - **Multi-state learning:** stability weighting automatically focuses on consistent icon/shape pixels across multiple positive examples while down-weighting fluctuating badges or backgrounds.
  - **Negative rejection:** spatial suppression zones around learned `"Not This"` examples prevent dodging via slight shifts.
  - **Search scopes:** fast `Near Spot` or coarse-to-fine `Whole Screen` pyramid search, plus optional `90% / 100% / 110%` scale tolerance.
  - **Separate X/Y axis scaling:** accurately tracks ultra-wide sliders and tall narrow elements.
- **Response Actions:** `TAP`, `DOUBLE_TAP`, `LONG_PRESS`, and `SLIDE / SWIPE` (follows matched element position when relative mode is enabled).
- **Classic Nodes Retained:** Existing circular Pixel Watchers (`W1...`), chained Clickers (`C1...`), saved setups, and interactive Demo Arena continue to work side-by-side.
- **Privacy:** Zero `INTERNET` permission. All screenshots, learned crops, profiles, and frames stay strictly on-device in private app storage.

---

## Verification & CI

- **Instrumented Tests (`app/src/androidTest/`):** 13/13 passed on Android 15 emulator (`Medium_Phone_API_35`), covering exact/shifted/full-screen matching, wide sliders, brightness dimming, dark↔light inversion, color distinction, multi-state learning, negative rejection, 110% scale tolerance, padded `ByteBuffer` capture, store persistence, and `ChangeDetector`.
- **GitHub Actions:** [.github/workflows/android-build.yml](.github/workflows/android-build.yml) builds debug APK, release APK, release AAB, and compiles tests on every push/PR to `main`.

*Note: Release APK/AAB are currently signed with the debug keystore for direct sideloading; replace the signing config in `app/build.gradle.kts` before publishing to Google Play.*
