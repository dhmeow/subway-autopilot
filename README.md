## Overview

`subway-autopilot` is an Android app that plays [Online Subway Race (OSR)](https://play.google.com/store/apps/details?id=com.qcreal.ug.quickrace) for you.

The app reads the device screen through MediaProjection, uses the captured bitmap to decide swipes, and sends those swipes through AccessibilityService. It is meant for testing and research only: the APK is debug-signed and the behavior is not proven safe for real value.

### What it does

- Opens a MediaProjection session to capture screenshots.
- Down-samples and crops toward the playfield ROI.
- Runs a heuristic vision pass: lane geometry, scanline occupancy, edge / color blobs, player-window scoring, and a value box.
- Builds a scene: player lane hint, hazards per lane, coin / power-up estimates, overlay and occlusion estimates.
- Runs a pure decision engine over the scene and issues UP / DOWN / LEFT / RIGHT when needed.
- Sends the gestures through AccessibilityService with retries and timing guards.

### How to build it

Android Studio is the main supported path. The project uses a Gradle wrapper, but `gradle/wrapper/gradle-wrapper.jar` is not committed; Android Studio will regenerate it when you import the project.

To build from the command line, first generate the wrapper with the included `gradlew` script (Android Studio can do this too), then run:

```
./gradlew :app:assembleDebug
```

The debug APK is written to `app/build/outputs/apk/debug/`. Install it on a device only for testing.

### Controls and settings

- `AppPrefs` holds sensible defaults for capture size, target FPS, sensitivity, and lane geometry; those defaults are tuned for standard portrait frames and may need adjustment per device.
- `AutopilotService` controls capture, analysis, decision, and gesture dispatch. It should be configured through `AppPrefs` or the service config before use.
- The service can be configured to operate over the app window or the whole screen, and to crop, skip, or rescale depending on the capture mode and device.

### Limits of the current implementation

- No autonomous gameplay has been demonstrated here. The code compiles and unit tests pass, but it has not been installed and exercised on a phone.
- Vision is heuristic, not a trained model. It can miss trains and barriers, misclassify hazards, and produce false candidates on busy backgrounds or coin lines. In the screenshot review it still missed some smooth trains and side-lane barriers, and one western-map frame showed a false left-lane hazard near the bottom.
- Power-up detection returned no candidates on the checked frames; treat power-up seeking as unverified.
- The coin counter is an estimate from detected blobs, not HUD reading; it will over/under-count.
- Player lane is tracked mostly from issued swipes, not from fully reliable visual detection. On restart or manual lane change it may take time to resync.
- The latest changes add a clipped-hazard signal so the engine does not wait on a bottom that the runner's own body hides, but reaction time can still be too late in real gameplay.
- Capture and overlays vary by device and OEM, including single-app vs whole-screen capture, aspect ratio, cutouts, and background limits.

### What was changed recently

- Step detection and reaction timing were retuned in the offline Python tool and mirrored into the app, including more bands, a tighter player mask, lower occupancy floors, and masked-bottom handling in the decision engine.
- Documentation was updated to match the current codebase.

### Files of note

- `app/src/main/java/com/subwayautopilot/vision/VisionAnalyzer.kt`: main vision pass.
- `app/src/main/java/com/subwayautopilot/vision/Playfield.kt`: lane and ROI geometry.
- `app/src/main/java/com/subwayautopilot/vision/SceneTypes.kt`: scene and hazard types.
- `app/src/main/java/com/subwayautopilot/engine/DecisionEngine.kt`: pure-strategy decision logic with unit tests.
- `app/src/main/java/com/subwayautopilot/service/AutopilotService.kt`: capture, timing, and gestures.
- `app/src/main/java/com/subwayautopilot/data/AppPrefs.kt`: tunables and defaults.
- `tools/analyze_screenshots.py`: offline Python analysis used during review.

### License

This project is provided as-is for testing and learning. It is not endorsed by the game publisher.
