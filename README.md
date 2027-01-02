## Overview

`subway-autopilot` is an Android app that plays [Online Subway Race (OSR)](https://play.google.com/store/apps/details?id=com.qcreal.ug.quickrace) for you.

The app reads the device screen through MediaProjection, uses the captured bitmap to decide swipes, and sends those swipes through AccessibilityService. It is meant for testing and research only: the APK is debug-signed and the behavior is not proven safe for real value.

### What it does

- Opens a MediaProjection session to capture screenshots.
- Down-samples and crops toward the playfield ROI.
- Runs a heuristic vision pass tuned on real gameplay frames of this game: colour classes remove track, snow, rails and pickups; what is left is cut into connected blobs; every blob is placed in the lane that holds its base row, and classified as train / barrier / unknown.
- Builds a scene: hazards per lane, overlay and occlusion estimates.
- Runs a pure decision engine over the scene with a perspective time-to-impact (computed from the screen height of each hazard) and issues LEFT / RIGHT / UP / DOWN when needed.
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
- The screen capture of the app freezes when the phone is screen-recording, so on-device runs cannot be recorded with the system recorder. Use another camera or the built-in debug overlay to check behavior.
- Vision is heuristic, not a trained model. On the supplied gameplay frames it now finds the side trains, the centre train close to the runner, and the red present box at the end of the second run. It still misses or misfiles some far or edge objects: the centre red box at about 9 s was merged with the left train, a passing snow pile on the right was reported as a train, and a far striped barrier in the right lane was reported as a low barrier.
- Jump (low barrier) and roll (high barrier) classification uses the shape of the blob (relative height and where the edges are). No close-up of a roll barrier exists in the checked footage, so HIGH_BARRIER is unverified; treat roll as experimental.
- Player lane is tracked from issued swipes only. It is reset to the centre lane when a new session starts; a manual lane change or missed swipe leaves it wrong until restart.
- Coins and power-ups are ignored on purpose: they are removed from obstacle detection and the engine does not move toward them.
- Capture and overlays vary by device and OEM, including single-app vs whole-screen capture, aspect ratio, cutouts, and background limits.

### What was changed recently

- Rewrote the vision pass, the lane geometry and the decision engine from frames of a real gameplay recording (886x1920 portrait): horizon at 0.22, collision at 0.70, ROI 0.40-0.80, player body masked from 0.55, HUD columns masked.
- Swipes: the engine now swipes only when the target lane is expected to stay clear until the runner has moved, picks the lane with the most time, and ignores the current lane for a short settle time after a swipe so it does not swipe back and forth.
- Threat detection: trains, walls of trains and boxes are found by colour-class blobs; a blob blocks every lane it covers at its base row.
- Time-to-impact is computed in perspective from the hazard's base row, so far objects are not treated like near ones; the approach rate is learned from the observed motion.
- Coin and power-up detection removed from the analyzer; collecting is off by default.
- Unit tests rewritten for the new engine (settle window, clamped hazard, rate learning, barrier choice).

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
