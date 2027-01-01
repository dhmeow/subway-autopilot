## Subway Autopilot

Android app that tries to play Online Subway Race (OSR) for you using MediaProjection + a heuristic vision pass + a pure decision engine.

This is a testable research build, not a polished product. The APK in releases is debug-signed.

## What it does

- Capture: MediaProjection screenshots, then down-scale, crop, and prepare the ROI for vision.
- Vision: lane geometry, scanline occupancy, edge + color blobs, player-window scoring, and candidate hazards / coins / power-ups.
- Decision: a pure Kotlin engine with unit tests. It reacts to hazards in the current lane and may change lanes for clearer escape routes or for coins / power-ups when both lanes are safe.
- Input: gestures are issued through AccessibilityService with retries and timing guards.

## Build

Open in Android Studio. The project is a Gradle wrapper project, but `gradle/wrapper/gradle-wrapper.jar` is not committed; import/regenerate it from Android Studio or `gradlew`.

Command-line debug build:

```
./gradlew :app:assembleDebug
```

The debug APK is in `app/build/outputs/apk/debug/`.

## Tunings in this update

These changes came from offline screenshot review and were mirrored from the offline Python tool into the app so the same constants are used everywhere:

- Band count 10 → 14 in vision.
- Occupied-cell floors: 0.085 / 0.030 / 1.35.
- Player silhouette mask narrowed: half 0.10, top safe 0.62.
- `LaneHazard.bottomClampedByMask` is set when the visible top sits inside the masked runner region.
- `DecisionEngine.ttiOf` now uses `Playfield.PLAYER_MASK_TOP_SAFE` for bottom-clamped hazards so the engine does not wait on a bottom the runner hides.
- Default target FPS 12 → 18.
- Capture max dimension 1280 → 960.
- README updated to match the current codebase.

## Known limitations

- No autonomous gameplay has been demonstrated here. The code compiles and unit tests pass, but it has not been installed and exercised on a phone.
- Vision is heuristic, not a trained model. It can miss trains and barriers, misclassify hazards, and produce false candidates on busy backgrounds or coin lines.
- Power-up detection returned no candidates on the checked frames; treat power-up seeking as unverified.
- Coin count is an estimate from detected blobs, not HUD reading.
- Player lane is tracked mostly from issued swipes, not from fully reliable visual detection.
- Capture and overlay behavior varies by device and OEM, including single-app vs whole-screen capture, aspect ratio, cutouts, and background limits.

## Where to look

- `app/src/main/java/com/subwayautopilot/vision/VisionAnalyzer.kt`
- `app/src/main/java/com/subwayautopilot/vision/Playfield.kt`
- `app/src/main/java/com/subwayautopilot/vision/SceneTypes.kt`
- `app/src/main/java/com/subwayautopilot/engine/DecisionEngine.kt`
- `app/src/main/java/com/subwayautopilot/service/AutopilotService.kt`
- `app/src/main/java/com/subwayautopilot/data/AppPrefs.kt`
- `tools/analyze_screenshots.py`

## Releases

- Source: [dhmeow/subway-autopilot](https://github.com/dhmeow/subway-autopilot)
- Release `v1.0.0` assets: [https://github.com/dhmeow/subway-autopilot/releases/tag/v1.0.0](https://github.com/dhmeow/subway-autopilot/releases/tag/v1.0.0)

On the next push to `main`, GitHub Actions rebuilds the APK, source zip, and SHA256SUMS, so the release asset checksum will change.
