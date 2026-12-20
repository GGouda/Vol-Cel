<p align="center">
  <img src="assets/icon.svg" width="120" alt="Volcel icon" />
</p>

<h1 align="center">Volcel</h1>

<p align="center">
  Progressive volume-key acceleration for Android (built for Samsung Sound Assistant's 150-step volume mode).<br/>
  Zero dependencies · 24.8 KB APK · No root · No Shizuku · Reads no screen content.
</p>

## Why

Setting Samsung Sound Assistant's **Change step volume** to `1` unlocks 150 media volume steps—great for whisper-quiet earbud listening at night, but painfully slow when holding Volume Up/Down during the day.

**Volcel** keeps exact `1 / 150` precision on single taps and smoothly accelerates when you hold a volume key:

| Input | Speed (`FrameLock-33ms-Gear6`) |
|---|---|
| Single tap | `1 / 150` step (native `adjustSuggestedStreamVolume`) |
| Hold `0.21s – 0.31s` | ~15 steps/sec (`1` step every `66 ms`, crisp detents) |
| Hold `0.34s – 0.67s` | ~30 steps/sec (`1` step / `33 ms`) |
| Hold `0.71s – 0.74s` | ~61 steps/sec (`2` steps / `33 ms`) |
| Hold `0.77s – 0.84s` | ~91 steps/sec (`3` steps / `33 ms`) |
| Hold `0.87s – 1.04s` | ~121 steps/sec (`4` steps / `33 ms`) |
| Hold `1.07s – 1.13s` | ~152 steps/sec (`5` steps / `33 ms`) |
| Hold `1.17s+` | ~182 steps/sec capped cruise (`6` steps / `33 ms`, `0↔150` in ~1.6s) |
| Non-Samsung / call / ring / alarm fallback | `20` steps/sec (`1` IPC / `50 ms`, never looped) |
| Screen off | Passes key straight to Android (`1 / 150` native Sound Assistant steps) |

## How it works

- Uses a minimal `AccessibilityService` with `flagRequestFilterKeyEvents` and `canRetrieveWindowContent="false"`.
- Runs all audio IPC on a dedicated `HandlerThread("VolcelWorker")` with an atomic hold-generation counter—zero Binder IPC on the main thread, instant hard stop on release (`0` post-release IPCs, queue depth `≤ 1`), and cached preference state.
- Keeps single taps 100% native via `AudioManager.adjustSuggestedStreamVolume(...)`, then runs a `FirstHoldCheck` empirical check after `0.21s` (after `MediaSessionService`'s async dispatch commits) to verify the tap steered `STREAM_MUSIC` before switching holds to 1-IPC Samsung fine volume (`semGetFineVolume` / `semSetFineVolume` via reflection, `33 ms` frame-locked ticks aligned to 60/90/120 Hz) with endpoint and stall/limit guards (every `12` IPCs normal / `5` IPCs above `85`).
- Falls back cleanly to rate-capped `50 ms` 1-IPC ticks on non-Samsung devices, active calls/VoIP/ringing/alarms, non-media volume mode, or reflection failure.
- Cancels immediately on `ACTION_UP`, `FLAG_CANCELED`, opposite volume key, any non-volume key (e.g. Power for screenshots), screen off (`isInteractive()`), `onInterrupt()`, `onUnbind()`, or `onDestroy()`.

## Build & Install (Windows PowerShell)

Requires JDK 11+ (`javac` + `keytool`) and `adb`. The build script fetches official Android `build-tools` + `android-35` `android.jar` into `%TEMP%` if not already cached.

```powershell
.\build.ps1
adb install -r build\Volcel.apk
```

Then enable **Volcel** in **Settings → Accessibility → Installed apps** (or via ADB):

```powershell
adb shell settings put secure enabled_accessibility_services com.volcel.app/.VolcelService
adb shell settings put secure accessibility_enabled 1
```
