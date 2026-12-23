# SecureScreen

[![F-Droid](https://fdroid.gitlab.io/artwork/badge/get-it-on.png)](https://f-droid.org/packages/com.securescreen.app/)
[![Buy me a coffee](https://img.shields.io/badge/Buy%20me%20a%20coffee-Support-yellow?logo=buy-me-a-coffee&logoColor=white)](https://buymeacoffee.com/adikul1023)

SecureScreen is a privacy-focused Kotlin Android app (Android 8.0+ / API 26–35) that blocks screenshots and screen recordings for selected apps or across the system using an Accessibility-trusted `FLAG_SECURE` overlay, completely offline with zero telemetry.

## Features

### Screen Protection
- **App-wise & System-wide Modes:** Protect only selected installed apps, or switch to System-wide protection for foreground apps, System UI, and interactive lockscreen notifications (while keeping screen-off/AOD free of overlays and the lockscreen usable).
- **Touch-Safe Trusted Overlay:** Uses an `AccessibilityService` (`TYPE_ACCESSIBILITY_OVERLAY`) with `FLAG_SECURE` so touches, system dialogs, and inline notification replies / keyboards keep working normally.
- **Recents & Transition Masking:** Keeps protection active during app switches and Recents transitions while tearing down overlays immediately on launchers/Home.
- **Quick Settings Tile & Persistent Notification:** Toggle protection directly from Quick Settings or notification actions (`Enable` / `Disable` / `Stop service`).
- **Optional Watermark Overlay:** Render a customizable timestamp and session ID watermark with adjustable opacity (requires Overlay permission only when enabled).

### Reliability & Automatic Recovery
- **Automatic Pause & Resume on Accessibility Toggle:** If Accessibility is turned off (manually or via automations such as MacroDroid for banking apps), SecureScreen cleanly tears down overlays, preserves your configuration, and automatically resumes protection when Accessibility is re-enabled.
- **Health State Machine & Interruption Alerts:** Tracks protection health (`Active`, `Paused`, `Recovering`, `Error`) and shows high-priority alerts (with configurable `0–30s` debounce) if the OS disables Accessibility or stops the service unexpectedly.
- **Multi-Layer Enforcement & Recovery:** Combines a `specialUse` foreground service, self-sufficient Accessibility fallback enforcement, `WorkManager` health checks, and `BootReceiver` startup after device reboot or app updates.
- **OEM Battery & Sleeping Apps Guide:** Built-in guidance and deep-links for Samsung, Xiaomi/MIUI/HyperOS, Huawei/Honor, Oppo/Realme/OnePlus/Vivo, and stock Android.
- **Opt-In Auto Re-enable Accessibility:** Optional `WRITE_SECURE_SETTINGS` integration with a guided **ADB (PC)** / **Shizuku & Shevery** setup dialog to automatically restore Accessibility if deactivated by the OS.

### Privacy, Localization & Updates
- **Local-Only Security Event Log & Diagnostics:** SQLite event timeline with search, severity filters, OS exit-reason tracking (`ApplicationExitInfo`), and redacted diagnostic report sharing.
- **Per-App Localization:** Supports **English**, **Español**, **Français**, **日本語**, and **中文（简体）** across the UI and all notifications/channels, refreshing active notifications immediately on language switch.
- **Direct In-App Updates:** Checks F-Droid and GitHub Releases, downloads and validates APKs locally in-app, and installs automatically via Shizuku/Shevery (when access is already granted) or via the standard Android installer.

## Get It

- **F-Droid:** https://f-droid.org/packages/com.securescreen.app/
- **GitHub Releases:** https://github.com/adikul1023/SecureScreen/releases

## Required User Setup

1. **Accessibility Service** *(Required)*: Enables the trusted `FLAG_SECURE` overlay without blocking touches or IME input.
2. **Usage Access** *(Required)*: Used alongside Accessibility window signals to detect the foreground app.
3. **Notifications** *(Android 13+)*: Required for ongoing status controls and unexpected-interruption alerts.
4. **Display over other apps** *(Optional)*: Requested only when you enable the **Watermark overlay** in Settings.
5. **Battery Optimization Exemption** *(Recommended)*: Prevents OEM battery managers from killing or sleeping the service.
6. **Auto Re-enable Accessibility** *(Optional / Opt-in)*: Requires granting `WRITE_SECURE_SETTINGS` once via ADB or Shizuku/Shevery. *Leave disabled if you use MacroDroid or another automation to temporarily toggle Accessibility off.*

## Known Limitations

- **Split-Screen, Pop-Up / Freeform, and PiP Windows (App-Wise Mode):** Android attributes foreground focus to whichever window you interact with. If you interact with another app outside the protected app's borders in Split View, Pop-Up View, or Picture-in-Picture, App-Wise protection may disengage while focus sits outside that window. For continuous coverage across Split-Screen, Pop-Up, or multi-window layouts, switch to **System-wide protection** on the main screen.

## Build & Test

1. Open the repository in Android Studio (Jellyfish or newer recommended) or build via Gradle CLI on a JDK 17 environment.
2. Ensure Android SDK (`compileSdk 35`, `minSdk 26`) is configured.
3. Run unit tests and build the release APK (`dependenciesInfo` is disabled for reproducible builds):
   ```bash
   ./gradlew testDebugUnitTest assembleRelease
   ```
4. Install on a physical Android 8.0+ device to test Accessibility and `FLAG_SECURE` behavior (requires `adb` or side-loading).

## Play Store Release

Please support me to bring the app to Play Store.

[![Buy me a coffee](https://img.shields.io/badge/Buy%20me%20a%20coffee-Support-yellow?logo=buy-me-a-coffee&logoColor=white)](https://buymeacoffee.com/adikul1023)

## Project Stats

![Stars](https://img.shields.io/github/stars/adikul1023/SecureScreen?style=flat)
![Commits](https://img.shields.io/github/commit-activity/m/adikul1023/SecureScreen?style=flat)
![Pull Requests](https://img.shields.io/github/issues-pr/adikul1023/SecureScreen?style=flat)
![Closed Pull Requests](https://img.shields.io/github/issues-pr-closed/adikul1023/SecureScreen?style=flat)
![Issues](https://img.shields.io/github/issues/adikul1023/SecureScreen?style=flat)
![Closed Issues](https://img.shields.io/github/issues-closed/adikul1023/SecureScreen?style=flat)
![Views](https://komarev.com/ghpvc/?username=adikul1023&repo=SecureScreen&style=flat)
