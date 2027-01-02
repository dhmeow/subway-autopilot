## Overview

`subway-autopilot` is an Android app that plays the 3-lane runner game shown in the user's recordings (Subway Surfers, 886x1920 portrait) for you.

The app reads the device screen through MediaProjection, uses the captured bitmap to decide swipes, and sends those swipes through AccessibilityService. It is meant for testing and research only: the APK is debug-signed and the behavior is not proven safe for real value.

### What it does

- Opens a MediaProjection session to capture screenshots.
- Down-samples and crops toward the playfield ROI.
- Runs a heuristic vision pass tuned on real Subway Surfers gameplay frames: colour classes remove track, snow, rails and their shadows, ties and pickups; what is left is cut into connected blobs; every blob is placed in the lane under its base band (counted per pixel), and classified as train / barrier / unknown. Blobs whose base is not on a track are dropped as scenery.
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
- The app cannot fix itself and has no internet permission by design (your requirement of a fully offline app). Self-checks only detect and show a problem: they do not change code or download updates. A code update needs a new APK built and installed.
- The screen capture of the app freezes when the phone is screen-recording, so on-device runs cannot be recorded with the system recorder. Use another camera or the built-in debug overlay to check behavior.
- Vision is heuristic, not a trained model. On the checked frames of the 51 s gameplay video it finds the left/right lane trains, the far centre train, the centre train close to the runner and the red-white jump barrier in the player's lane. Known errors: a thin lamp pole on the left edge of the left track is reported as a left-lane hazard; the red-white striped panel of a jump barrier can show up as a tall blob (type TRAIN) until its lower part is found; the tunnel and power-up camera views (jetpack, hoverboard) have a different perspective and are not modelled.
- Jump (low barrier) and roll (high barrier) classification uses the shape of the blob (relative height and where the edges are). No close-up of a roll barrier exists in the checked footage, so HIGH_BARRIER is unverified; treat roll as experimental.
- Player lane is tracked from issued swipes only. It is reset to the centre lane when a new session starts; a manual lane change or missed swipe leaves it wrong until restart.
- Coins and power-ups are ignored on purpose: they are removed from obstacle detection and the engine does not move toward them.
- Capture and overlays vary by device and OEM, including single-app vs whole-screen capture, aspect ratio, cutouts, and background limits.

### What was changed recently

- Fixed the vision pass so it can run at all: the ground mask and the ROI mask were created with zero size, so the first OpenCV combine threw an exception on every frame. The service caught it and sent no status update, which left the panel at "Waiting for Subway Surfers / 0.0 FPS". Version 1.0.1.
- Added self-checks and visible errors: a tiny synthetic frame runs the whole vision pass before capture starts, a vision exception is shown in the panel (red ERROR pill, error text, FPS stays live), and a watchdog reports "No screen frames" when the capture sends nothing for 3 s.
- Rewrote the vision pass, the lane geometry and the decision engine from frames of real gameplay recordings (886x1920 portrait).
- Re-measured the lane geometry from 51 s of Subway Surfers gameplay (rail-line fit): vanishing point (0.446, 0.236), the runner's lane is drawn near the screen centre (x = 0.446 + 0.099 * (y - 0.236)), lanes fan out by 1.268 per lane per unit of (y - 0.236), track rails span 0.29 per unit of (y - 0.236). ROI is now 0.31-0.82, so far trains and barriers that enter at row 0.33 are seen about 1 s earlier than before.
- Player mask split into a narrow head strip (x +-0.13 from 0.56) and a wide body strip (x +-0.30 from 0.63) so the big Santa outfit and the pet no longer count as obstacles.
- Ground classes extended with rail shadow (S up to 205, V down to 105) and shadowed lavender (H 112-145, S 55-160, V 90-139); HUD masks updated (left column x<0.24 y>0.60, right cards x>0.84 y<0.50).
- Lane assignment now uses the pixel count of the base band inside each lane cell (0.6 of pixels, else best lane plus any second lane >= 0.3), and blobs are merged across a 0.05 ROI gap so a train base is not split off.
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
