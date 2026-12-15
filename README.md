<p align="center">
  <img src="assets/icon.svg" width="120" alt="VolAccel icon" />
</p>

<h1 align="center">VolAccel</h1>

<p align="center">
  Progressive volume-key acceleration for Android (built for Samsung Sound Assistant's 150-step volume mode).<br/>
  Zero dependencies · ~17 KB APK · No root · No Shizuku · Reads no screen content.
</p>

## Why

Setting Samsung Sound Assistant's **Change step volume** to `1` unlocks 150 media volume steps—great for whisper-quiet earbud listening at night, but painfully slow when holding Volume Up/Down during the day.

**VolAccel** keeps exact `1 / 150` precision on single taps and smoothly accelerates when you hold a volume key:

| Input | Speed |
|---|---|
| Single tap | `1 / 150` step |
| Hold `0.32s – 0.70s` | ~18 steps/sec (`1` step / 55 ms) |
| Hold `0.70s – 1.15s` | ~44 steps/sec (`2` steps / 45 ms) |
| Hold `1.15s – 1.65s` | ~100 steps/sec (`4` steps / 40 ms) |
| Hold `1.65s+` | ~170 steps/sec (`6` steps / 35 ms) |
| Screen off | Falls back to safe `1 / 150` native Sound Assistant steps |

## How it works

- Uses a minimal `AccessibilityService` with `flagRequestFilterKeyEvents` and `canRetrieveWindowContent="false"`.
- Calls standard Android `AudioManager.adjustSuggestedStreamVolume(...)`, which natively respects Samsung's `1/150` Sound Assistant step size (and automatically switches to call/ring/alarm streams when active) without Shizuku or hidden APIs.
- Cancels immediately if another key (e.g. Power for screenshots, or the opposite volume button) is pressed.

## Build & Install (Windows PowerShell)

Requires JDK 11+ (`javac` + `keytool`) and `adb`. The build script fetches official Android `build-tools` + `android-35` `android.jar` into `%TEMP%` if not provided via `ANDROID_HOME`.

```powershell
.\build.ps1
adb install -r build\VolAccel.apk
```

Then enable **VolAccel** in **Settings → Accessibility → Installed apps** (or via ADB):

```powershell
adb shell settings put secure enabled_accessibility_services com.volaccel.app/.VolAccelService
adb shell settings put secure accessibility_enabled 1
```
