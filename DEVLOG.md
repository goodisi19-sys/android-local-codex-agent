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
- 0.5: measured profile routing (40 passed tests, lint 0 errors); 0.4 and 0.5 GitHub Actions completed successfully (52276921206 and 52277624518).
- 0.6 experimental: package-installed ARM64 PIE worker for pinned MiniCPM5 2B and LCO, LCW1 bounded protocol, separate CPU probe, one model in memory, real 2B smoke gate before explicit 15B experiment. Reproducible CI source build; MIT notice included. No model or executable fetched at runtime except pinned model weights. On-device execution unverified. Resume checks use per-asset partial files and strict HTTP ranges; finish with full SHA-256.

- Actual desktop x86_64 CPU tests (4 threads, ctx512, same pinned worker): 2B exact SHA verified; load 998 ms, peak 1,603,432 KiB RSS, strict 1/5 tasks; app smoke prompt 17+28 answered 45. 15B LCO exact 6,819,610,624 bytes and SHA verified but load failed at CPU backend alloc-only expert tensor (upstream missing CPU support). LCO launch disabled pending verified correction; not a device result.
- 0.6 GitHub Actions completed successfully (run 52279679881). Cloud scratch reset during later experiments; public source and saved APK survived. Qwen3 4B is best tested baseline so far; report contains partial Qwen3.5 and verified blocked Gemma desktop attempt.
- 0.7 development: added bounded app-private workspace list and literal text search; agent can read latest exact development-branch Actions job/failed-step metadata; manual selected-run diagnostics and local-only bounded log tail; chat end anchor and jump-to-latest preserve older-message reading. Standalone Kotlin/JVM core 21/21 and GitHub client/scoped 23/23 tests passed. Full Android integration/CI/device checks are separate gates.
- 0.7 passed 67/67 full Android unit tests, lint 0 errors, local signed APK and GitHub Actions run 52283053391 successful. Phone test pending.
- 0.8 development: after exact approval, bounded task continuation uses the same transcript and remaining original step budget, records each verified host result separately, asks fresh confirmation for new mutations, rejects stale/expired/replayed tokens, preserves earlier completed work on stop/error. Standalone core tests 25/25 passed, including four new continuation regressions. Full Android integration and physical checks pending.
- Independent 0.8 review found stale dialog and lifecycle receipt risks. Hardened exact confirmation ID matching, keyed 120s auto-expiry, same-task live state and explicit partial status on exhausted budget. Successful local/scoped/direct GitHub host actions record an app-private bounded, atomic, redacted receipt before model continuation; no raw approval token is stored. Verified receipt view restores in Logs. Core standalone 29/29 and GitHub standalone 23/23 tests passed, including idempotence/cancellation/journal-failure scenarios. Full Android CI pending. Exact native-worker cache added for dev branch builds; artifact integrity and architecture rechecked; no model weights or signing keys cached.

### 0.9 candidate (2026-12-28)
- 0.8 CI passed 75 unit tests and Android emulator synthetic write/approval/continuation/copy/receipt relaunch smoke (run 52293338824). User received real chat screenshots. Contrast fix and direct-read extension require fresh verification.
- Deterministic read/list for exact simple requests and bounded single format repair; no model required for direct read. GitHub issue/PR and branch compare metadata only, fixed scope.
- A follow-up emulator check timed out waiting for final reply while IME was open. Adjusted keyboard test and follow-latest drag tracking; rerun required, no claim of passing the updated build.

### 0.10 candidate (2026-12-28)
- 0.9 ARM build passed; repeated UI smoke found clipboard read null after reply, fixed host copy handler and targeted exact response button/foreground verification; emulator rerun required.
- Added real allowlisted Toybox diagnostics using stdin, not a shell. Added compact prompt fallback on preflight only; preserve current request and verified results, output limit is partial.
- Independent security review: fixed model-facing reads of disguised PEM/private-key documents (local and GitHub), invalid UTF-8/control data, bounded read; corrected invalid-plan repair message to preserve prior verified actions. 76/76 integrated host tests, Android CI pending.

### 0.11 candidate (2026-12-28)
- Visible Codex agents completed independent GitHub build correlation and safe Android navigation designs; implemented typed exact push-run read and direct user app chooser. No model app-launch access. 83/83 integrated host tests.
- 0.10 real Toybox Android test passed twice, 99 unit tests and ARM APK builds passed. Clipboard check remained unstable after confirmation/IME; separate real restored-chat clipboard scenario now tests exact button and actual system clip, independent of write confirmation scenario. No claim until new instrumented test passes.

### 0.12 candidate (2026-12-28)
- 0.11 passed 106 unit tests, 0 lint errors, and all three instrumented emulator scenarios (actual Toybox, synthetic model confirmation/restart/direct reads, actual system clipboard). Promoted exact 7507367 to dev/initial. No physical iQOO inference proof.
- Optional pinned 382 MB Qwen3 0.6B Q4_0 CPU/NPU diagnostic: two sequential requested backends, no auto-routing/chat, own-process HTP selection log classified without exposing raw lines, no hardware execution claim. Native source and model pointer verified. Added explicit stop.
- Development delivery CI can publish four bounded debug APK transfer parts with SHA manifests to avoid the oversized combined ZIP timeout; separate private debug re-signing still required.
- Added host-only durable build intent coordinator with atomic compare-and-set, one-shot dispatch permit (not connected to network), push observation resumes from private store and can be abandoned explicitly without canceling remote runs. 7/7 standalone tests. Instrumentation will verify actual private Android store roundtrip; no auto-dispatch/retry yet.
- First 0.12 Android compile failed from incorrect NativeProfile field decodeSpeed; fixed to decodingSpeed.

### 0.13 candidate — real-model validation without user installs (28 Dec)
The owner asked for no intermediate APK installations. Added a separate genuine Qwen3 4B host-CPU + Android UI CI, with pinned server and weight hash, memory-capped host process, emulator RAM measurements and real filesystem effects rather than scripted LLM replies. This does not claim SM8750, embedded JNI, GPU or NPU parity. Added replay tests for measured phone available-memory readings with explicit hypothetical Android thresholds. Fixed localhost cancellation and explicit truncated completions: a stopped request releases the connection, and a length-terminated JSON-looking model response cannot execute a tool. Standalone core tests 24/24 passed (including held loopback read cancellation); full CI pending.

0.13 first real-model CI 52323759762: pinned Qwen3 4B actual host load and AVD boot successful. Actual write proposal 32.416 s; exact file content after user confirmation verified, follow-up 17.037 s. Stop acknowledged in 428 ms; no write on cancellation. Read of unseen value did not meet UI assertion; actual output missing from first diagnostic log, so not counted as passed. Next test records dedicated smoke transcript and normal scrolling, preserving exact value assertion. Host decode 6.36–6.93 t/s on this x86 runner, not Snapdragon. Guest MemTotal 6,072,644 KiB, MemAvailable 4,306,392 KiB at test start. Cgroup MemoryPeak alone undercounts shared mmap file pages; added process RSS/PSS evidence. Host comparison exact 4B and 9B run separately.
Integrated independently tested durable workflow_dispatch coordinator (42 GitHub unit tests passing locally) and one explicit accessibility click policy (9 policy tests passed independently). UI uses separate exact preparation/confirmation and read-only reconciliation; only explicitly opted-in workflow reports a correlated dispatch, legacy manual launch is labelled uncorrelated. Screen click is physically triggered by Android accessibility button after reviewing target and arming one short-lived permit; full fresh tree/window comparison, no background or model action. Full Android integration and actual accessibility exercise are not yet proven.

Exact 16fc76a candidate passed ARM verification, synthetic UI, and both actual host Qwen3 4B Android UI scenarios (run 52333275087, SHA verified): 36.253s write proposal, 15.054s confirmed continuation, 10.654s unseen exact value read, 0.652s stop; host selected exact path via actual model then deterministic verified copy. No generated model output fabricated. Accessibility test bound service but button availability not yet verified.
Added bounded text-only repo snapshots with exact branch/blob identity, separate new folder, no overwrite and explicit confirmation; previous snapshot comparison. Added ZIP/APK structural metadata + SHA256 direct and typed model tools without extraction or shell, signature NOT VERIFIED. JVM integration and additional Android CI pending.
