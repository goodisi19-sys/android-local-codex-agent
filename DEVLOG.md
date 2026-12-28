# Development log

This is an experimental Android agent, not a released or physically validated product.

## 2026-12-28
- Android Kotlin / Compose M3 shell; full-screen chat, model, GitHub, task, log, device and files pages.
- Pinned Qualcomm GenieX SDK 0.10.0; CPU/GPU request paths and synthetic native profiling. Qwen2.5 1.5B and Qwen3 4B Q3_K_S weights are pinned to public files; 4B file matches an earlier separate device test, not this application.
- Model downloads use per-file size + SHA-256 validation, model-specific disk checks, bounded RAM heuristics, explicit user-triggered downloads. MiniCPM5 15B Q4, Qwen4 35B Q2 and Qwen3-VL 4B are experimental download-only entries pending actual runtime compatibility.
- Agent loop supports bounded local workspace and selected-repository read/prepare actions. Review of write/commit/workflow execution is one-use and exact, separate from model. GitHub PAT encrypted with Android Keystore; branch/SHA review, no default branch writes; actions/artifact downloads scoped to repository/run. No autonomous shell or Android UI input yet.
- Local session history is bounded, app-private (not an encrypted vault), excludes backup and does not replay pending actions after interruption. Android screen preview is manual and local; no automatic accessibility input.
- GitHub CI: 0.2 commit 01a7424… run 52275178108 successful (debug, unsigned release, tests/lint); 0.3 commit 1fb08f1… run 52275642255 successful. 0.4 commit fd04d24… local build successful (36 tests, zero lint errors, debug signature verified; lint warnings recorded). Device install, runtime performance, full UI, and end-to-end live GitHub workflow remain unverified.
- MiniCPM5 low-memory LES backend: separate experiment; not yet integrated or physically tested.

## Release gates still open
- On-device clean install, UI portrait/IME, model downloads, cold/warm CPU and GPU requested load, truthful hardware proof, memory/thermal, multilingual tool quality, cancellation and full task flow.
- Test live GitHub identity, selected dev branch, confirmed edit, Actions and artifact using an explicitly authorized test repository.
- Model routing and fallback must use actual measured results. No paid queries or automatic downloads.
- Safe Android action automation, fully supported advanced models, and full terminal/workflow orchestration are not complete.
- Review architecture, security and UI independently after integration.
