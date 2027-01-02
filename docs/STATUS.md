# Subway Autopilot — status (offline, honest)

## What exists

- Offline app: no INTERNET permission, no cloud, no account. Vision runs on the phone with OpenCV.
- Real vision path: `VisionAnalyzer` + structured scene `SceneAnalysis`.
- Crash fix already in `main`: zero-size `Mat` masks in `VisionAnalyzer` are replaced with correctly sized masks.
- Richer decision brain: multi-hazard per lane + per-hazard TTI + look-ahead lane choice, behind `SceneAnalysis.richHazards`. The old single-hazard path is still the default for existing tests.
- Debug overlay: `DebugView` in the floating panel, shown only when the DEBUG toggle is on and the snapshot carries debug data. It shows lane cells, hazard boxes, and per-hazard TTI. It is labeled `DEBUG DATA` and is not a proof of what the real vision sees.
- Offline simulator: synthetic `SimFrame`/`SimUniverse`/`SimController` in `app/src/test`, runs the real brain against ground-truth scenes and records a trace. Not an Android service/accessibility path.
- Tests: 19 engine tests + 10 simulation tests pass locally.

## What is proven here

- The richer brain can choose a safe lane instead of only detecting, in simulation.
- Multi-hazard same-lane uses the nearest hazard for TTI.
- Look-ahead prefers a larger TTI when the immediate lane is tight.
- Low barrier -> jump, high barrier -> slide, train in centre -> dodge to a side, both lanes blocked -> stays.
- The debug packet is produced and reaches the overlay.

## What is not proven here

- On-device gameplay: no phone in this workspace.
- Real `VisionAnalyzer` output matching the simulator's geometry: the simulator tests use the structured scene, not the bitmap, so they test the brain directly. The fake bitmap path exists but is not required for the local test.
- Perfect detection, perfect TTI, perfect avoidance: the vision path is heuristic.
- Learning on the phone: there is no learning in the current app. "Make it learn by itself" is not offline-verifiable here.

## Honest limits (shown in the app)

- Detection can miss hazards or react too late.
- TTI is a perspective estimate, not the real game clock.
- Debug overlay is debug data for testing, not a proof of real vision.
- No internet, no training on the phone.

## Next steps that need a phone/screen recording or more work

- Run against real Subway Surfers frames / on-device and tune the vision path.
- Decide whether to add an offline training/analysis path (play traces, retune rate/horizons). This is separate from the current app and is not provable here.
- Add more simulation scenarios if needed before touching more of the app.
