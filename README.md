# Local Codex (development)

Native Android Kotlin/Compose agent project, independent of NeuroFusion. Development slice: full-screen chat, loopback OpenAI-compatible API, GenieX CPU/GPU-requested adapter, pinned Qwen2.5 1.5B and Qwen3 4B downloads, opt-in experimental Omni CPU worker, bounded workspace tools, GitHub branch-scoped read/prepare actions + typed REST client, and manual screen preview service. Real inference, model routing, GPU offload and user-confirmed GitHub mutations on Android remain to be verified; no NPU or large MoE support is claimed. No root required. Do not treat this development branch as a finished release.

Build with JDK 17, Android SDK 35, Gradle 8.10.2. `gradle :app:testDebugUnitTest :app:lintDebug :app:assembleDebug`.
The GitHub workflow builds debug and unsigned release outputs. Never commit model weights or personal access tokens.

Third-party notices: GenieX v0.10.0 is a published Maven dependency. Its BSD-3-Clause notice is bundled at assets/licenses/GenieX-BSD-3-Clause.txt. SDK terms: https://www.qualcomm.com/site/terms-of-use . Models are separately downloaded from pinned public origins, not packaged with this app; see [runtime notes](app/src/main/java/io/localcodex/agent/runtime/RUNTIME.md) for origins, license, sizes and checksums. Experimental entries explicitly forbid running until compatibility is established.

### Experimental MiniCPM runtime

The 0.6 app packages a pinned, independently built ARM64 CPU worker rather than downloading an executable. Select MiniCPM5 2B, verify the runtime on the phone, download the pinned public GGUF, load it, then run the smoke test. The 15B LCO profile is download-only for now: the unmodified desktop CPU test found missing alloc-only buffer support in the pinned LES backend. An isolated desktop-only adaptation enabled inference but did not demonstrate better quality. Android load remains blocked. [Desktop test report](experiments/minicpm-omni/CLOUD-TEST-2026-12-28.md). No GPU/NPU/model compatibility or Android execution is claimed until measured. Sources and build instructions: `experiments/minicpm-omni/`. Large model transfers retain compatible partial bytes with strict HTTP Range validation and verify full size and SHA-256 before installation.

### 0.7 developer workflow (in verification)

The local agent can discover visible app-private files, run bounded literal text search and inspect the latest selected development branch Actions job/step metadata. The user can inspect a selected run and a bounded local-only job log preview. No raw job log is passed to the model. Writes, commits and workflow dispatch continue to require exact one-shot confirmation. The chat preserves scrolling when reviewing older replies. Physical UI, live repository workflow and hardware tests are still required.

### 0.8 task continuation (CI verified, device pending)

Confirmed changes continue the same task within its original bounded model-call budget. Every subsequent change still requires a separate exact-payload confirmation. Verified host results remain visible even if the follow-up step fails or is stopped. Pending approvals are never replayed across tasks or after expiry. Confirmed host action receipts are persisted in an app-private redacted ledger with no replay. [Android CI run](https://github.com/goodisi19-sys/android-local-codex-agent/actions/runs/52286488914) passed unit tests, lint and assembly for commit `bdc63e2`; installation, actual Android inference and keyboard behavior are separate acceptance gates.

### 0.9 deterministic tools (in verification)

Explicit single-operation local file reads and root listing now work without a loaded model; compound or ambiguous requests keep the normal model path. Responses are labeled as local tool results, bounded, and not passed as raw history to the model. The JSON plan parser accepts one exact fenced JSON value and supports a single bounded repair after validation failure without executing the rejected action. Scoped repository issues, PR and branch comparison expose limited, redacted metadata only; no raw patch or issue body. No device performance or live GitHub access claim.

### 0.10 terminal diagnostics and context recovery (in verification)

The terminal backend executes only fixed Android Toybox applets `sha256sum`, `wc -l`, and `wc -c`, reading a bounded verified app-private file snapshot via stdin. No shell, arbitrary commands, network, or writes. It enforces timeout/cancellation and returns only the digest/count. Exact direct requests and model tool proposals share the same backend. If the runtime rejects a prompt for context before generation, the agent retries once with compact tool schemas and may omit only preceding ordinary chat, retaining the current request and host results. Truncated generation is reported as partial and never executes a partial plan. Real Android execution must be verified by the emulator scenario; Gradle and Python execution on-device remain unimplemented.

### 0.11 selected application and exact push-run status (in verification)

The device page can show launchable applications available under Android's launcher intent visibility rules, not all installed packages. A user selects and opens an exact launcher component; the model cannot launch it. Revalidate the component right before launching. The separate manual screen preview remains one-time and user-triggered, rejects sensitive/password/locked screens, no background capture and no automatic model access.

GitHub can read one explicitly selected workflow's push-run status for a captured development branch SHA. The response is correlated by repository, branch, SHA, event and workflow, not merely the newest build. Ambiguous/incomplete matches are not success; a changed branch invalidates current-head interpretation. No extra dispatch or automatic retry is performed. Full persistent build orchestration is a later step.

### 0.12 optional NPU experiment (in verification)

A small pinned diagnostic-only GGUF may be downloaded explicitly to compare CPU and requested Hexagon NPU with the same synthetic prompt. The model never enters normal chat/auto routing. Native device-selection messages, if readable from the app's own process, are reported as hints rather than proof of hardware computation. No NPU support claim until physical verification.

Current push-build observation also uses a durable private intent record that can be reconciled after app relaunch. Ambiguity is not silently resolved and a different unresolved observation requires an explicit stop. A separately tested one-shot dispatch permit state machine exists but is not wired to HTTP submission in this candidate.
