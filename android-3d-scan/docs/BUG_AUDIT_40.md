# Offline 3D Scanner — 40-point static audit

Date: 2026-12-19  
Target branch: `offline-3d-scan-v1`  
Remediation branch: `offline-3d-scan-v2-surface-mesh`

This is a code-review ledger, not a claim that 40 separate runtime crashes were reproduced. Items 1–12 are concrete defects or functional gaps found in the original code and addressed in the remediation branch. Items 13–40 are missing safeguards, accuracy limits or device-test cases that must be verified before production use.

## Confirmed code defects / functional gaps found in the original prototype

| No. | Finding in original branch | Impact | Remediation status |
|---:|---|---|---|
| 1 | Point collection stopped permanently when the quality profile reached its point cap. | The later sides of the object were never accumulated. | Fixed: oldest voxel entries are evicted to keep the live scan window moving. |
| 2 | The quality picker only changed sparse point count / voxel spacing. | “Maximum quality” did not build a denser surface. | Fixed in part: quality now selects local stereo resolution, key-frame cap, depth hypotheses and mesh budgets. |
| 3 | The saved PLY was a sparse ARCore feature-point cloud. | It was not a triangle mesh and could not show actual surface gaps. | Surface PLY and triangle preview added. |
| 4 | The coverage display measured viewing directions only. | A green direction cell did not prove the corresponding physical surface was reconstructed. | Fixed in part: the viewer hatches triangles by multi-view support. Direction grid remains guidance only. |
| 5 | Frame counter increased before the JPEG and sidecar were successfully written. | UI could report images that did not exist on disk. | Fixed: count increments only after both files commit. |
| 6 | Photo-write exceptions were silently swallowed. | A missing photo could be mistaken for a complete capture. | Fixed: last write error is retained and surfaced in project metadata. |
| 7 | Camera intrinsics were not saved with the captured pose. | Reconstruction had to guess focal length and principal point. | Fixed: image intrinsics are recorded in each frame sidecar. |
| 8 | JPEG and pose sidecar were written as independent final files. | A crash could leave an unmatched photo or metadata file. | Fixed: both are written to temporary files; sidecar commit failure removes the JPEG. |
| 9 | No back-pressure existed for pending image writes. | Slow storage could retain too many native camera images. | Fixed: bounded queue rejects and closes excess images. |
| 10 | YUV conversion assumed even dimensions and did not validate plane bounds. | Odd image dimensions / unusual row stride could cause conversion failure. | Improved: dimensions are cropped to even values and each plane read is bounds-checked. |
| 11 | Source-photo JPEG quality was set relatively low for later texture use. | Fine surface details could be lost before reconstruction. | Improved: JPEG quality raised from 72 to 88. |
| 12 | No model viewer or surface export existed. | Even a generated surface could not be inspected in 3D. | Added: interactive textured preview and binary PLY surface export. |

## Required safeguards / accuracy checks not yet proven on the physical target device

| No. | Check / limitation | Why it matters | Verification needed |
|---:|---|---|---|
| 13 | Camera-frame blur rejection | Blurry images create incorrect correspondences. | Capture a sharpness score and compare against real test clips. |
| 14 | Exposure consistency | Large exposure changes reduce patch matching reliability. | Test locked and automatic exposure in changing light. |
| 15 | White-balance consistency | Colour changes create texture seams. | Compare adjacent views under mixed lighting. |
| 16 | Rolling-shutter distortion | Fast phone motion bends geometry. | Test slow versus fast motion. |
| 17 | Key-frame overlap | Insufficient overlap prevents reliable stereo matches. | Measure feature / patch overlap between selected frames. |
| 18 | Camera-baseline sensitivity | Too little translation gives weak depth; too much loses overlap. | Sweep the baseline range on A22 recordings. |
| 19 | Lens-distortion correction | Unmodelled distortion bends peripheral geometry. | Add calibrated distortion coefficients and validate. |
| 20 | Camera intrinsics after crop / rotate | Incorrect coordinate transforms shift projected points. | Verify image dimensions and intrinsics against ARCore test frames. |
| 21 | Moving-object rejection | Motion violates the static-scene stereo assumption. | Test moving hands / people in the scene. |
| 22 | Repetitive-pattern rejection | Similar patches can match at the wrong depth. | Add uniqueness and geometric consistency tests. |
| 23 | Textureless-area handling | Plain walls may provide no stable correspondence. | Ensure such regions are marked low-confidence, not invented. |
| 24 | Reflective-surface handling | Reflections are view-dependent. | Verify that mirrors / glossy objects remain marked uncertain. |
| 25 | Transparent-surface handling | RGB cameras do not directly observe transparent geometry. | Test glass and clearly report non-reconstructable regions. |
| 26 | Occlusion validation | A source camera may project a point behind a nearer surface. | Add depth-buffer / visibility consistency checks. |
| 27 | Depth-range validation | Current search range is approximately 0.18–3.5 m. | Test near and far objects; expose range in the UI. |
| 28 | Depth-hypothesis precision | Coarse depth planes can produce stepped geometry. | Benchmark more hypotheses and sub-plane refinement. |
| 29 | Surface-normal consistency | Adjacent triangles may flip or form spikes. | Add normal consistency and outlier filtering. |
| 30 | Hole / boundary classification | A low-support triangle is not the same as a topological hole. | Run edge-manifold analysis and report both independently. |
| 31 | Mesh watertightness | Open surfaces are expected for partial scans. | Add mesh diagnostics; never claim watertightness without a test. |
| 32 | Texture seam handling | Per-photo UV projection can produce visible seams. | Blend exposures and choose the best source view per face. |
| 33 | Texture-atlas export | Current preview uses multiple source-photo textures rather than one atlas. | Add atlas packing / baking if a single-file material workflow is required. |
| 34 | Texture memory budget | Ten reduced textures still consume GPU memory. | Check GL texture limits and measure device memory. |
| 35 | Reconstruction cancellation | Native / CPU work must stop promptly without corrupting saved photos. | Test cancel during each reconstruction stage. |
| 36 | Thermal throttling | Long CPU plane sweeps may heat the phone. | Observe Android thermal status and adapt work rate. |
| 37 | Low-memory recovery | Large key-frame sets can exhaust app memory. | Test on 4 GB and lower-memory variants; add low-memory abort tests. |
| 38 | Storage quota / cleanup | Captures and output meshes can accumulate. | Add project management, free-space checks and user-controlled cleanup. |
| 39 | Lifecycle interruption | Screen rotation, backgrounding or process death can interrupt capture. | Test pause/resume, process kill and crash recovery. |
| 40 | Galaxy A22 physical validation | Emulator / CI builds do not prove sensor, camera and GPU behaviour. | Run the documented capture and reconstruction checklist on the exact device variant. |

## Acceptance rules

- A red-hatched face means the reconstruction has insufficient supporting multi-view evidence; it is not a measured guarantee that a physical hole exists.
- A completely absent mesh region cannot be drawn as a face. Its open boundary must be reported separately.
- The current preview stores face UVs to original capture photos and renders those photos as per-triangle texture batches. It does not yet bake a single texture atlas.
- CI success only proves compilation and APK packaging. It is not a substitute for physical-device geometry, texture, memory or thermal validation.
