# Manga Overlay 4.2 — Fast Core Design

Date: 2026-12-18 · Status: awaiting approval · Base: MangaOverlay-main (v4.1, code 14)

## Why

User request (Thai): improve all functions, speed, accuracy, resolution of text
detection; may use C/Rust and write own functions to avoid external loading;
must detect text like the sample screenshots; faster tagging; seamless
overwrite of original text.

Approach chosen by user: **expand the existing Zig core** (not C, not Rust,
not hand-written OCR).

## What exists today (verified in source)

- Android/Kotlin app. `Scan.kt` = detection (Sauvola -> CCL -> lines ->
  blocks -> reading order). `Ocr.kt` = ML Kit reads per-block crops made by
  `Scan.renderBlock`. `OverlayService` = overlay tracking while scrolling.
- `zcore.zig` native core, compiled `-nostdlib -fPIC` for arm64-v8a, no NDK,
  no libc: gray, adaptive Sauvola, colorMask, CCL, dilate, inpaint,
  fillMasked. Kotlin fallback exists for every function.
- `Tracker.kt` uses **OpenCV** (LK optical flow + phase correlate),
  allocating many Mats per frame. OpenCV is only used for tracking.
- ML Kit (`com.google.mlkit:text-recognition:16.0.1`, bundled model) is
  only used to *read characters* in crops. Everything else is own code.

## Detection gaps vs the sample images

1. **Rotated text** (pink translucent panel, ~25°): `buildLines` requires
   horizontal overlap; glyphs fragment, block crop is axis-aligned junk.
2. **Large display text** (NOW, LET'S GO HOME): `classify()` drops any
   glyph taller than `maxH = max(minH*3, 12% of width)`.
3. **Gradient/colored text** (teal->blue on rock): detection is luma-only;
   hue-only contrast is invisible where luma matches background.
4. **Occluders over text** (silhouette flares, bats over blue panel):
   glyphs split into fragments; no gap bridging in the OCR crop.
5. **Seamless erase**: `fillMasked` = linear interpolation per scanline
   (H+V, 2 passes). On gradients/translucent panels it leaves visible
   smear streaks.
6. **Speed**: one shared `Native.Buf` + `Mutex` in `Ocr` serializes all
   scans; `fillMasked` allocates `FloatArray(3n)` per block; `inpaint`
   and `autoDarkThreshold` allocate full-frame arrays per call;
   `renderBlock` allocates several full-crop arrays + scaled Bitmaps;
   Capture computes downscaled gray pixel-by-pixel in Kotlin;
   Tracker/OpenCV allocates per frame.

## Goals (v4.2, versionCode 15)

Own-code everything except character reading (ML Kit stays, isolated):
- Detect rotated, large, and hue-contrast text like the samples.
- Bridge thin occluders in OCR crops.
- Harmonic (diffusion) seamless fill for erased patches.
- Remove OpenCV entirely; own Zig tracker.
- Buffer pooling + allocation removal; allow 2 concurrent scans.
- Raise OCR crop quality (deskewed, closed glyphs, line height ~48px).

## Non-goals

- Hand-written OCR replacing ML Kit (accuracy on handwritten manga fonts
  would collapse; rejected explicitly).
- C/Rust rewrite (toolchain cost, no gain over existing Zig build).
- Translator changes (network chain stays; offline dict fallback stays).
- Rotating the Thai TextView itself (Thai text stays horizontal inside
  the axis-aligned block bbox; deskew applies to detection + OCR crop).

## Design

### 1. Native core additions (`zcore.zig` + `jni_zcore.c` + `Native.kt`)

All new functions follow existing rules: caller-owned buffers, no alloc,
no stdlib, C ABI. Kotlin fallback for each.

- `zErode(m,w,h,r,out,run)` — separable erosion twin of `zDilate`;
  enables morphological closing for occluder bridging.
- `zColorAdaptive(argb,w,h,win,minDist,minLuma,outDark,outLight,
  colSum)` — scrolling local-mean RGB (i32 column sums x3). Pixel is
  text if color distance from local mean > minDist AND (luma diff >
  minLuma OR that distance is mostly chroma). Polarity by luma-sign vs
  local mean (hue-only pixels go to nearer-luma side; `renderBlock`
  color branch draws them black-on-white anyway). Integer arithmetic
  only; no sqrt (compare squared distance).
- `zFillHarmonic(argb,w,h,mask,acc,wt,iters)` — seamless erase v2:
  init with existing H+V fill passes, then Jacobi diffusion iterations
  inside mask only (3x3 average of known/filled neighbours) =
  harmonic inpainting, smooth on gradients. 2px feather ring:
  outer dilate-1 ring blends 50% toward original to hide the seam.
  Buffers supplied by Kotlin crop-scratch pool (no per-block alloc).
- `zTrackStep(prev,cur,w,h,pts,...)` — sparse block matching for the
  tracker: fixed grid of patch centres (passed in), coarse-to-fine
  SAD search (step 4, then +-4 refine, sample step 2 in patch).
  Returns per-point dx,dy,out params; Kotlin takes median + inliers
  (same acceptance logic as current `lkTranslate`). Also
  `zMeanAbsDiff` for the still-check with mask rectangles applied
  in Kotlin by zeroing? Mask handled by passing rect array; points
  inside mask rects are skipped by grid construction in Kotlin.
  Zoom/similarity tracking dropped in v1 (existing lost->rescan flow
  covers pinch-zoom until a similarity pass is added later).
- `zGrayDown(buf, rowStride, pixelStride, w, h, q, out, sw, sh)` —
  Capture's 2x2-averaged downscaled gray in native code, called via
  direct ByteBuffer address.

Optimization of existing `zAdaptive`: switch column sums to i32/i64,
integer isqrt for stddev. Same Sauvola semantics, no f64 per pixel.

### 2. Scan integration (`Scan.kt`)

- `classify()` gains a **big tier**: glyphs with `maxH < h <= max(30%w,
  minH*6)` and sane fill (0.18..0.95) go to `GlyphSet.big`; they form
  their own lines/blocks (display text, SFX). Normal tier unchanged.
  MaxHp default 12 -> 20 for new installs.
- **Color layer** (auto mode): run `zColorAdaptive` + CCL as a third
  polarity `color`, its lines must pass stricter validation
  (height CV <= 0.35, fill median 0.15..0.9, colour-distance contrast
  instead of ring luma contrast). Gray layers unchanged, dedupe
  (`dedupeBlocks`) merges overlaps. Disable-able via new pref
  `colorLayer` (default on). This is the gradient-text path.
- **Rotation**: per polarity set, estimate text angle from glyph
  neighbour slopes (centroid pairs to the right within 2.5*maxH gap,
  height ratio < 2.5; median slope, require MAD small). If
  |angle| >= 4°, group lines in rotated (u,v) coordinates; store
  `angleDeg` on Line/Block. Bbox stays axis-aligned (union).
- `renderBlock`: crop bounds expanded by rotated bbox corners when
  angle != 0; sample labels/gray with inverse rotation (deskewed
  crop for ML Kit); glyph keep-mask closed with r=2 (dilate+erode)
  to bridge occluder cuts; target line height 48px (cap 2200 kept).
- `buildItem`: use `zFillHarmonic` (pref `seamless`, default on;
  falls back to `fillMasked`); scratch buffers from a size-keyed
  cache instead of `FloatArray(3n)` per block; `inkOf`/`bgOf` share
  the ids array built in `buildItem` (no rescan).

### 3. Concurrency / buffers (`Native.kt`, `Ocr.kt`)

- `Buf` pool of 2 (full scan + strip scan): `acquire(w,h)` blocks
  when exhausted; `release(buf)` returns it. `Scan.run` acquires,
  `ScanResult` carries the buf handle; `Ocr.scan` releases in
  `finally` after items are built (patch bitmaps are copies, the
  async translation Deferred never touches layer data).
- `Ocr.scanGate` Mutex removed; ML Kit concurrency still gated by
  existing `Semaphore(3)`. Single-threaded `Buf` invariants hold
  because each scan owns its Buf exclusively until release.
- `inpaintDarkLines` / `autoDarkThreshold` reuse the scan's Buf
  scratch (labels/dilate run arrays, dark buffer) instead of
  allocating full-frame arrays.

### 4. Tracker without OpenCV (`Tracker.kt` rewrite, deps)

- `Tracker` keeps its public API (`step(gray, mask): Step?`, `reset()`),
  same Q=3 downscaled gray input, same median/inlier acceptance.
- Points: deterministic grid (~12x16) skipping masked rects and
  low-variance patches (variance computed in Kotlin on the small
  gray, cheap). Motion from `zTrackStep` on matching grid between
  frames; still-check via `zMeanAbsDiff` on samples.
- Remove `org.opencv:opencv:4.9.0` from `build.gradle.kts` and
  `OpenCVLoader.initLocal()` from `OverlayService`. APK loses the
  OpenCV native libs; startup loses the OpenCV load failure path.

### 5. Prefs / UI

New prefs (defaults on): `colorLayer`, `deskew`, `seamless`.
MainActivity gains three toggle rows + maxHp default 20 text update.
Engine status line: "Zig native (เร็วสุด) + OCR อ่านตัวอักษร" wording.
Version 4.2 / code 15.

## Performance expectations (honest bounds)

- Detection pixel work is unchanged asymptotically (O(N) per pass,
  +1 color pass in auto mode). Wins come from: integer adaptive,
  no per-block/per-frame allocations, 2-way scan parallelism,
  native downscale+tracking (no OpenCV Mats), cheaper renderBlock.
- No benchmark claims before measurement on device/host test;
  ztest will print per-function timings for a 160x120 synthetic and
  a 1080x2400 synthetic pattern to compare old vs new fill/adaptive.

## Testing

- Host: extend `ztest.zig` (`tools/build-zig.sh` host variant) with
  property tests: erode/dilate vs brute force on random masks;
  closing bridges a 3px gap; colorAdaptive recall on synthetic
  teal-text-on-gray and white-on-yellow patterns; harmonic fill
  MSE on a linear gradient vs old fill (must be lower); trackStep
  recovers known translation of a synthetic pattern.
- Angle estimator: Python prototype on synthetic glyph boxes
  (rotated -25°, 0°, multi-line 0°) before porting to Kotlin.
- Full app: build APK with gradle (SDK in CI or local install),
  install on device, verify on the sample page types: yellow panel,
  white balloon, pink rotated panel, blue translucent panel,
  NOW LET'S GO HOME display text. SFX (AAAAAAGH) must be dropped by
  the repeated-letter garbage rule in `Ocr.isGarbage`.
- Kotlin fallbacks for new native functions implemented for every
  native path (used when .so missing); kept simple and correct.

## Risks

- Buf lifetime bugs (use-after-release) — mitigated by pool size 2,
  acquire/release only in `Scan.run`/`Ocr.scan`, host tests cannot
  catch Android lifecycle issues; device test required.
- Color-layer false positives on busy artwork — mitigated by
  stricter validation + pref toggle; device check on fiery pages.
- ABI mismatch between `Native.kt` and `jni_zcore.c` — single
  source of truth list in the implementation plan; build the .so
  with zig and check exported symbols with `nm -D`.
- Zoom tracking regression (no similarity): pinch-zoom scroll will
  fall to lost->rescan path. Acceptable, documented.

## Deliverable

Updated source tree (`manga-v42/`), rebuilt `libzcore.so` if zig is
available in the environment (else CI builds it via existing
workflow), APK built locally if Android SDK can be provisioned,
otherwise source zip + build instructions. SHA-256 reported.

## Addendum 2026-12-18 (user request): 3D overlay + 3D tagging

- Every `Block` carries a perspective quad (TL,TR,BR,BL from glyph-corner
  hull extremes) and a perspective score (opposite-edge length mismatch).
  This is the 3D tag: text plane, not just axis bbox.
- `renderBlock`: when the block is rotated or perspective, sample the OCR
  crop through the homography rect->quad (deskew is the rectangular special
  case; keystone/trapezoid panels are the general case), bilinear gray,
  nearest labels, closing applied in rect space.
- Overlay: when persp score > 0.10 and `perspective3d` pref on, Thai text is
  rendered to a rect bitmap, warped by the inverse homography into patch
  space, and composited onto the (seamlessly filled) patch bitmap, so the
  translation lies on the same tilted/receding plane as the original.
  Mild cases keep the horizontal TextView path.
- Quad stored on `Item` normalized to patch size (scale-invariant under
  container scale/rebase).
