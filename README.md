# Subway Autopilot

An offline Android overlay assistant for **Subway Surfers**. It captures the screen with MediaProjection, analyses the frame locally with OpenCV, shows a movable/resizable floating control panel, and sends swipe gestures through an Accessibility service.

> **Status: test build — autonomous gameplay is NOT yet demonstrated.**
>
> The project builds and its unit tests pass. It has **not** been installed or run on a phone, and autonomous play has **not** been verified in the real game. Offline checks against public store screenshots show that the heuristic vision still misses or misclassifies some real obstacles. Do not treat this as a proven autoplayer; treat it as a foundation to install, test and tune on-device.

---

## Deliverables

| File | Where |
| --- | --- |
| Debug APK (arm64-v8a, ~37 MB) | [Releases → v1.0.0](../../releases/tag/v1.0.0). GitHub Actions builds it from this source (`.github/workflows/build-apk.yml`) and attaches it with `SHA256SUMS-release.txt`. |
| Project source | This repository. It is the complete Android Studio / Gradle project. |
| Original hand-off files | `dist/` in the chat workspace: `SubwayAutopilot-1.0.0-arm64-debug.apk`, `SubwayAutopilot-1.0.0-source.zip`, `SHA256SUMS.txt` |

APK facts:

- Package: `com.subwayautopilot`, version `1.0.0` (versionCode 1)
- `minSdk 29` (Android 10), `targetSdk` / `compileSdk 35`
- ABI: `arm64-v8a` only (matches Redmi Note 15 5G and other arm64 phones)
- Signed with the **Android debug key** (APK Signature Scheme v2). Not a release build; no release keystore was created.
- Permissions requested: `SYSTEM_ALERT_WINDOW`, `FOREGROUND_SERVICE`, `FOREGROUND_SERVICE_MEDIA_PROJECTION`, `POST_NOTIFICATIONS`, `REQUEST_IGNORE_BATTERY_OPTIMIZATIONS`.
- **No `INTERNET` permission.** The app cannot send screen frames, analytics or any other data off the phone. There is no account, cloud service, subscription, ADB or root requirement.

---

## Install on a Redmi Note 15 5G (HyperOS)

1. Copy the APK to the phone and open it in Files. Allow **Install unknown apps** for the file manager when asked, then install.
2. Open **Subway Autopilot**.
3. Grant the four access rows on the main screen:
   - **Display over other apps** — tap the row, enable *Subway Autopilot*.
   - **Accessibility gestures** — tap the row, open *Installed apps* → *Subway Autopilot gestures*, enable it and accept the warning. The service can **send gestures only**; it cannot read screen text or window content. If the row shows **Reconnect**, toggle the service off and on in Accessibility settings.
   - **Battery optimization** — tap the row and allow *No restrictions* / *Don't optimize*. If the direct request is blocked, follow the dialog: Settings → Battery → Battery optimization → All apps → Subway Autopilot → *No restrictions*.
   - **Screen capture** — nothing to grant in advance; Android asks each time you press Start.
4. HyperOS extras (recommended if the panel disappears or capture stops):
   - Settings → Apps → Autopilot → **Autostart**: allow.
   - Open recent apps, pull down/long-press the Subway Autopilot card and **lock** it.
   - Settings → Battery → **Battery saver**: set to *No restrictions*.
   - Allow notifications so the foreground-service notification stays visible.
   - Exact menu names vary slightly by HyperOS version and region.

---

## Start and controls

1. Open Subway Surfers once so it is in recent apps.
2. In Subway Autopilot press **Start Autopilot**, read the dialog, then **Continue**.
3. Accept Android's screen-capture prompt. If Android offers **single-app sharing**, pick **Subway Surfers**. Otherwise choose the whole screen and keep the floating panel off the track area.
4. The foreground service starts, the floating panel appears, and the main app moves to the background. Open Subway Surfers.
5. Use the panel:
   - **START / RESUME / PAUSE / STOP**
   - Drag the **header** to move the panel; drag the **footer strip** to resize it; tap the collapse control to shrink it to a pill.
   - Readouts: overall status, **FPS**, **DETECT** (WAIT / CLEAR / HAZARD / PAUSED / BLIND), and **COINS EST.** (an estimate, not HUD OCR). Detailed mode adds coin and power-up counts to the status line.
   - The panel is `FLAG_NOT_FOCUSABLE`, so game touches outside the panel pass through. Panel position, size and collapsed state are remembered.
   - The panel sits in the top-left by default. If it overlaps the analysed playfield, those rows are excluded from vision; move it off the lanes for best results.
6. **STOP** ends capture. Screen capture consent is for one session; press Start again for a new session.

---

## What it tries to do

Vision loop each analysed frame:

1. Downscale the captured frame to 270 px wide, blur, run Canny edge detection.
2. Mask the runner's own silhouette/arms near the bottom using the engine's current lane, so the player is not mistaken for a hazard.
3. Sample edge density in three perspective lane trapezoids across 10 depth bands (`y = 0.44 … 0.75`). Lanes fan out quickly with a lateral perspective model.
4. Mark a cell occupied when its edge density is clearly above both an absolute floor and the clearest lane at the same depth. Rail texture cancels out; trains, barriers and ramps stand out.
5. Group at least **two** occupied bands into a candidate; scan rows upward from its bottom to measure real pixel height and whether edges are top-heavy (overhead gap).
   - height ≥ 0.68 lane widths → **TRAIN**
   - top-heavy and ≥ 0.28 → **HIGH_BARRIER** (slide)
   - ≥ 0.50 → **UNKNOWN** (treated like a train)
   - otherwise → **LOW_BARRIER** (jump)
6. Detect gold blobs as coins (single coins and merged coin lines, area and shape gates, count estimated by area). Detect larger round saturated blobs as power-ups. Coins/power-ups go to the nearest lane, even near the screen edge.
7. Estimate a visual player-lane hint from edge + colour density in lower-lane windows. The engine accepts this hint only at confidence ≥ 0.85, because nearby trains/coins frequently score higher in real frames.

Decision engine (pure Kotlin, unit-tested):

1. **Survive first.** Jump low barriers, slide under high barriers, change lane for trains/unknowns when time-to-impact is inside the horizon. A lane change requires the target lane to be clearly safer; if both side lanes are blocked, it does not move.
2. **Do not move without reason.** Cooldowns prevent repeated jumps/slides and swipe spam.
3. **Coins/power-ups last.** Change lane for treasure only when the current lane is clear and the target lane has no hazard within 0.70 s. Survival always wins.
4. Estimates downward hazard speed from frame-to-frame movement and adapts reaction timing. The lane state is updated when a swipe is issued and rolled back if the gesture fails. After a long loss of gameplay (game over/menu), the run state resets to the centre lane.

---

## Settings

Changes apply live while Autopilot runs.

| Setting | Range | Default | Effect |
| --- | --- | --- | --- |
| Detection sensitivity | 50–150 % | 100 % | Scales edge thresholds; higher flags hazards sooner but adds false alarms |
| Analysis rate limit | 6–20 FPS | 12 FPS | Caps vision/decision rate to save CPU |
| Swipe duration | 60–250 ms, step 10 | 110 ms | Gesture duration sent to Android; shorter is faster but can be missed |
| Collect coins and power-ups | on/off | on | Allows safe lane changes for treasure |
| Detailed readout | on/off | off | Shows coin/power-up counts in the panel status |
| Reset to defaults | — | — | Clears all settings |

---

## Architecture

```
MainActivity            permissions UI, start flow, MediaProjection consent
SettingsActivity        live tuning controls
AutopilotApp            OpenCV runtime initialisation
service/
  AutopilotService      foreground service owning ImageReader + VirtualDisplay,
                        vision thread, engine loop, overlay, notification
  OverlayController     programmatic floating panel (drag/resize/collapse)
  AutopilotAccessibilityService  dispatchGesture swipes only
vision/
  Playfield             perspective lane model and ROI constants
  VisionAnalyzer        OpenCV heuristic pipeline
  SceneTypes            SceneAnalysis, LaneHazard, LaneTarget, enums
  OpenCvRuntime         loads libopencv_java4.so (arm64-v8a)
engine/
  DecisionEngine        survival-first rules, speed estimate, coin estimate
data/AppPrefs           SharedPreferences wrapper
state/AutopilotState    StateFlow snapshot for UI/overlay
ui/EdgeToEdge           status/navigation bar inset handling
```

One foreground service owns capture, vision, decisions, overlay and notification. The Accessibility service only sends gestures (`canPerformGestures=true`, `canRetrieveWindowContent=false`). The overlay uses `TYPE_APPLICATION_OVERLAY`; `FLAG_SECURE` is deliberately not used because it can black out capture.

Build stack: Kotlin 2.0.21, AGP 8.7.3, Gradle 8.9, JDK 17, OpenCV Maven artifact `org.opencv:opencv:4.12.0`.

### Build from source

Requirements: JDK 17 and Android SDK platform/build-tools 35, `ANDROID_HOME` set. From the project root:

```bash
./gradlew :app:assembleDebug :app:testDebugUnitTest
```

The APK is written to `app/build/outputs/apk/debug/app-debug.apk`. The project can also be opened directly in Android Studio (Gradle sync uses the included wrapper).

Notes for this repository:

- The Gradle wrapper JAR (`gradle/wrapper/gradle-wrapper.jar`) is a binary file and is not stored here. Run `gradle wrapper --gradle-version 8.9` once in the project root to recreate it, or let Android Studio download Gradle.
- The GitHub Actions workflow `.github/workflows/build-apk.yml` does not need the wrapper JAR: it installs Gradle 8.9 directly, builds the debug APK, runs the unit tests and attaches the APK to the `v1.0.0` pre-release.

`tools/analyze_screenshots.py` is a **development-only** Python port of the analyzer for offline sanity checks on screenshot files. It is not part of the APK and needs Python with OpenCV and NumPy.

---

## Verification performed

| Check | Result |
| --- | --- |
| `:app:assembleDebug` | Build succeeded, APK produced |
| `:app:testDebugUnitTest` | 17 / 17 tests passed (`DecisionEngineTest`) |
| `:app:lintDebug` (run before the final vision tuning) | 0 errors, 55 warnings (unused resources, small text sizes, dependency update notices, locked portrait, battery policy notice) |
| APK signature / alignment / badging | Verified after the final build: v2 debug signature, zip-aligned, arm64-v8a OpenCV libraries present, permissions as listed above, no `INTERNET` |
| Offline screenshot sanity check | Six public portrait gameplay frames (four Google Play, two App Store) were run through the Python analyzer port and inspected as annotated images (see below) |
| Install on a phone / live game | **Not done** |
| Autonomous gameplay | **Not demonstrated** |

### What the offline screenshot checks showed

Public marketing frames are not live gameplay, but they exposed real problems that were fixed:

- The runner's own body/arms/feet were being flagged as near hazards in the current lane and could leak into side-lane windows. A player-zone edge mask, a lower ROI cutoff and a minimum of two occupied bands removed those self-detections in the ground-running frames.
- Coin detection was filtering out almost every real coin. Loosened gold thresholds, acceptance of merged vertical coin lines, nearest-lane assignment and area-based counting now produce coin targets in all six frames.
- Side lanes were too narrow at mid-distance. The wider lateral fan now covers side barriers/trains better.
- The visual player-lane hint was often confidently wrong (nearby trains/carts scored higher than the runner). It is now ignored unless confidence is very high; lane tracking relies mainly on the engine's own issued swipes.

### Known limitations (still open)

- **No roof-running state.** On train roofs the runner is not on the ground; the engine has no "stay on roof" logic and may misread roof edges or jump/slide at the wrong time.
- **Heuristic vision is not a trained detector.** In the screenshot checks it still misses some smooth trains and side-lane barriers, sometimes misclassifies a barrier as high/low or train, and produces false candidates from busy backgrounds and coin lines. One western-map frame still shows a false left-lane hazard near the bottom.
- **Power-up detection returned zero candidates** on all six checked frames; treat power-up seeking as unverified.
- **Coin counter is an estimate** from detected blobs (clusters counted by estimated area). It does not read the HUD and will over/under-count. It was not checked against real pickups.
- **Player position is tracked primarily by issued swipes**, not by reliable visual detection. After a game restart or manual lane change, the engine resets to the centre lane after a long invalid period; it may be wrong until then.
- **Capture and overlays vary by device/OEM.** Single-app capture vs whole-screen capture, screen aspect ratio, cutouts and HyperOS background limits can change the geometry or stop the service. Geometry constants were fitted to standard portrait frames, not measured on the Redmi Note 15 5G.
- **No release signing.** The APK is debug-signed; install it only for testing.
- **No device/emulator run.** OpenCV loading, MediaProjection, Accessibility gestures, the overlay and HyperOS background behaviour are implemented but have not been exercised on hardware.

**Next step before any "it plays the game" claim:** install on the Redmi Note 15 5G, open Subway Surfers, start Autopilot, watch the DETECT readout and gameplay, and tune thresholds/geometry with real screen recordings. Until that is done, this project should be described as a built, unit-tested prototype with unproven gameplay.
