# Offline 3D Scanner for Android

**Target:** Samsung Galaxy A22 / Android 13  
**Application ID:** `jp.a09848281.offline3dscan`  
**Source version:** `0.2.0` (red-hatched directional coverage prototype)

This is an isolated Android Studio project. It does not replace the existing Typing Vision Lab files in the parent repository.

## Implemented in 0.1.0

- Native Kotlin Android application.
- ARCore camera background rendered with OpenGL ES 2.0.
- Live ARCore tracking state.
- Low / Standard / High / Maximum point-cloud density limits.
- Automatic collection and voxel de-duplication of ARCore tracking points.
- Stable scan-anchor coordinate frame for point-cloud aggregation across frames.
- Relative camera poses stored in the same scan-anchor coordinate system.
- Low-rate automatic capture of camera source images with camera poses.
- Temporary scan data in private internal storage.
- Manual save after stopping the scan.
- PLY 1.0 ASCII point-cloud export through Android's document picker.
- Camera and tracking stop when the app leaves the foreground.
- No INTERNET permission, backend, telemetry endpoint, or cloud processing.

## Scan coverage guide

The camera view includes a 24 × 8 directional coverage grid. A red diagonal hatch means that viewing direction has not yet been observed; yellow means one pass; green means a second pass. The grid is relative to the initial camera orientation and updates only while AR tracking is valid.

**This is a viewing-direction coverage aid, not a verified map of missing physical surface polygons.** Without a supported depth source or dense reconstructed mesh, the app cannot truthfully identify every hidden or unobserved surface patch. The coverage snapshot is included in the saved project manifest.

## Important quality limitation

The current PLY is a **sparse ARCore visual-tracking feature point cloud**. It is useful for validating tracking and collecting initial scan data, but it is **not** a dense photogrammetry reconstruction, watertight mesh, or textured model. ARCore describes its point cloud as estimated 3D points intended for visualization/debugging, and notes that its characteristics may change between API versions.

Not yet implemented: dense point-cloud fusion, surface reconstruction, texture baking, hole filling, scan history UI, GLB, OBJ mesh, STL, true surface-level coverage heatmap, and guided movement recommendations. This prototype labels its output honestly; it is not yet equivalent to Scaniverse.

## ARCore and offline operation

Google's supported-device list includes Galaxy A22 and Galaxy A22 5G. Neither is marked as Depth API capable in that list, so this prototype does not assume hardware depth sensing.

ARCore runs through the separately installed **Google Play Services for AR** runtime. This app deliberately does not invoke the runtime installation flow and does not request internet permission. The AR runtime must already be installed and usable before switching the phone to airplane mode. If it is missing or disabled, AR tracking cannot start.

The app itself has no network permission. Captured frames, pose sidecars, and PLY data are written to private app storage. Android's document picker is used only when the user explicitly exports a PLY file.

## Build

Open this folder as an Android Studio project, use JDK 17, and let Gradle resolve the Android Gradle Plugin, Kotlin plugin, and ARCore SDK dependencies on the development computer. Build with **Build > Build Bundle(s) / APK(s) > Build APK(s)**.

Debug APK output:
`app/build/outputs/apk/debug/app-debug.apk`

The first development build needs dependencies in the Gradle cache or downloaded on the development computer. The app's scan workflow itself is designed to run offline.

Pushing changes under `android-3d-scan/` to branch `offline-3d-scan-v1` starts the Android GitHub Actions workflow. It uploads the debug APK as the `offline-3d-scan-debug-apk` artifact.

## Device test checklist

1. Confirm the exact Galaxy A22 variant and Android 13 build.
2. Confirm Google Play Services for AR is installed before switching to airplane mode.
3. Launch the app and grant camera permission.
4. Start a scan and move slowly around a matte, textured object in even lighting.
5. Confirm tracking remains stable and the point count increases.
6. Stop the scan and verify that camera usage stops.
7. Save internally and export `offline_scan.ply`.
8. Open the PLY in a desktop point-cloud viewer and inspect coordinate continuity.
9. Repeat in airplane mode while monitoring memory, temperature, and stability.

## Next milestones

1. Profile the exact A22 variant and verify ARCore tracking stability.
2. Improve frame selection with camera pose delta, blur, and overlap checks.
3. Validate camera calibration and the image/pose dataset.
4. Add sparse multi-view triangulation and denser point-cloud fusion.
5. Add surface reconstruction and texture baking with chunked memory limits.
6. Add GLB / OBJ / PLY / STL exporters and round-trip tests.
7. Add hole detection / repair while distinguishing observed geometry from inferred geometry.
8. Add scan history, recovery, and storage quota controls.

## License notes

ARCore is distributed by Google under its applicable SDK terms. Review current ARCore SDK terms and third-party dependency licenses before redistributing modified builds.
