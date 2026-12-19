# Offline 3D Scanner for Android — v0.3.0 preview

**Target:** Samsung Galaxy A22 / Android 13  
**Application ID:** `jp.a09848281.offline3dscan`  
**Branch:** `offline-3d-scan-v2-surface-mesh`  
**Operation:** offline on-device capture and reconstruction. No network permission or cloud reconstruction.

## What is included

- ARCore camera background and tracked point-cloud preview.
- Capture of source photos with the corresponding ARCore camera pose and image intrinsics.
- Bounded asynchronous photo storage. Each JPEG and JSON sidecar is written to a temporary file and committed as a pair.
- Local CPU multi-view stereo (plane sweep using normalized patch correlation) from the captured views.
- Triangulated surface mesh, photo-projected UV coordinates per triangle, and a per-vertex photo-colour fallback.
- 3D model viewer with drag orbit, pinch zoom, original capture-photo textures, and red diagonal hatching on actual reconstructed triangles with insufficient multi-view support.
- Binary PLY surface export with vertex RGB and a per-face support count.
- Textured OBJ ZIP export: OBJ face UV coordinates, an MTL material per source photo and reduced JPEG texture images are packed together. Faces with insufficient multi-view support are also placed in a separate OBJ group.
- Local working files remain in the app's private storage. The app does not upload photos or geometry.

## About the red hatching

The directional coverage grid is retained as a capture guide, but it is not used as a substitute for surface coverage.

During reconstruction, each candidate surface triangle records:
- which captured photograph it was projected from;
- its UV coordinates in that photograph;
- the number of other views that produced a sufficiently strong matching patch.

Faces with fewer than three supporting observations are rendered with red diagonal hatching directly on the 3D surface. The red hatch means **insufficient multi-view evidence**, not a guaranteed physical hole. A completely absent triangle cannot itself be drawn; boundary gaps are a separate mesh-topology condition.

## Texture representation

The viewer binds the original key-frame photographs as textures and draws triangles in per-photo batches using the UVs saved for each face. Per-vertex RGB is retained as a fallback and in the PLY export.

This version does **not** bake all images into one UV atlas. It uses a multi-image UV material representation in the preview renderer. The PLY export contains vertex colours rather than UV/material data. The optional OBJ ZIP carries UV/material data and its reduced source photographs, but it is not a single baked texture atlas.

## Reconstruction limits

This is an experimental, fully local CPU multi-view stereo implementation, not a substitute for a calibrated industrial scanner or a full Scaniverse-equivalent photogrammetry pipeline.

- The depth search currently covers approximately 0.18–3.5 metres from a key frame.
- It requires at least three usable photos and sufficient camera translation / view overlap.
- Low-texture walls, repetitive patterns, moving subjects, blur, reflections, transparent materials and strong exposure changes can produce missing or false depth.
- The mesh is not guaranteed watertight. Red hatching marks low multi-view support; it does not prove the true shape behind a missing region.
- The maximum number of key frames, image size, depth hypotheses, vertices and faces is capped by the quality profile to protect phone memory.
- Rendering loads up to ten reduced-size photo textures; a missing photo falls back to vertex colour.
- Device-specific speed, heat and memory performance on the Galaxy A22 has **not yet been confirmed by a physical-device test**.

Galaxy A22 / A22 5G is not assumed to have a supported ARCore Depth API. The reconstruction therefore uses captured RGB views and tracked camera poses rather than claiming hardware depth sensing.

## Build

Open this folder as an Android Studio project with JDK 17, or let the repository Actions workflow build the debug APK:

- Workflow: [Offline 3D Scanner Android APK](https://github.com/a09848281-prog/ta/actions/workflows/android-3d-scan-apk.yml)
- Artifact name: `offline-3d-scan-debug-apk`
- Debug output: `app/build/outputs/apk/debug/app-debug.apk`

The app's scanning and reconstruction pipeline does not require network access. The development computer needs Gradle / Android Gradle Plugin / ARCore dependencies available for the build.

## Test checklist

1. Install on the exact Galaxy A22 variant and confirm Google Play Services for AR is already installed.
2. Test in airplane mode after ARCore has been installed and enabled.
3. Scan a matte, richly textured, stationary object with even lighting.
4. Capture overlapping photos from several distinct camera positions.
5. Stop capture; wait until the saved-frame count stops changing.
6. Build the 3D model, inspect the real surface hatch, orbit the model and pinch to zoom.
7. Export the surface PLY and open it in a desktop PLY viewer.
8. Export the textured OBJ ZIP and open the extracted OBJ with its MTL and textures folder in a desktop 3D viewer.
9. Repeat with a plain surface, a reflective surface, a low-light scene and a longer scan.
10. Record build duration, peak memory, thermal state, frame count, mesh count and failure reason.

## Current verification status

GitHub Actions checks whether the Kotlin project compiles and packages a debug APK. That does not establish that multi-view stereo produces a geometrically accurate model on a physical Galaxy A22. Physical-device validation remains required before calling this a production-quality scanner.
