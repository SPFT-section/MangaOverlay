# SDD ledger — plan: docs/superpowers/plans/2026-12-18-fast-core.md
Pre-flight: interfaces shared Native<->JNI<->Scan for Tasks 2,3,5,6 — signatures fixed in plan Interfaces; no conflict found.
BASE 7e1cd85
Builder-check rulings (2026-12-18):
R1 Samples/device: no sample files/device in env; tune constants on synthetic patterns + defaults in plan; user device-tests GH-Actions APK. Pool: size-keyed, idle cap 1/size (full 1080x2400 Buf ~34MB; strip buf small) — cost if wrong: memory on low-RAM, mitigated by cap.
R2 Mixed angles: PER-CLUSTER angle (proximity clusters via expanded-bbox union, angle per cluster, uv grouping inside cluster; validateLines rotation-aware alignment in uv). Cost if wrong: complexity/bugs, protected by Python prototype + synthetic host checks.
R3 Concurrency scope (a): Scan/Ocr overlap-capable only; OverlayService busy serialization unchanged. Remove scanGate, pool provides exclusivity.
R4 Tracker: coarse search +-24 Q3 px step4 + refine; fallback large-patch pass (6x4 grid, search +-32) when points/inliers insufficient; no FFT phase. Cost: blank-page churn possible, lost->rescan covers.
R5 Polarity matrix: explicit color mode preserved byte-for-byte; auto color layer pol="colorA" only in auto mode; dark/light modes unchanged.
R6 SFX rule: in isGarbage, gated by dropGarbage; drop if letters>=7 AND dominant letter share>0.70. Cost: long repeated-letter screams >=7 dropped (accepted; SFX in samples is art).
R7 Build: GitHub Actions per user instruction (token via env only, never written to repo/files/logs).
Task 1-4 (native): complete pending ledger line — ztest2 ALL OK (erode vs brute, closing, color recall, harmonic MSE 17.5 vs old 85.8, trackStep +-1px, grayDown match). Ruling: harmonic uses Gauss-Seidel+SOR omega1.6 (Jacobi 40iter did not converge low-freq modes in test). Ruling: zAdaptive left f64 (semantics vs JS ref preserved; ints deferred). libzcore.so arm64 built, symbols verified via nm.
Ruling R8 (user addendum): 3D = per-block quad tag + homography warp for OCR crop and Thai text compositing (persp>0.10); mild rotation keeps TextView path. Cost if wrong: warp artifacts on mild quads — gated by score threshold + pref.
Task 5 angle prototype: PASS (nearest-right-neighbour-by-distance slopes; 0deg rejected, +-25deg recovered; mixed global rejected -> per-cluster required).
