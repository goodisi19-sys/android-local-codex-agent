# Local Codex (development)

Native Android Kotlin/Compose agent project, independent of NeuroFusion. First vertical slice: chat, loopback OpenAI-compatible API, embedded GenieX CPU adapter, verified Qwen2.5 1.5B model download, bounded workspace tools, GitHub branch-scoped read/prepare actions + typed REST client, manual screen preview service. Real device inference, model routing and user-executed GitHub mutations remain to be verified; app does not claim support for GPU/NPU or large MoE models. No root required. Do not treat this development branch as a finished release.

Build with JDK 17, Android SDK 35, Gradle 8.10.2. `gradle :app:testDebugUnitTest :app:lintDebug :app:assembleDebug`.
The GitHub workflow builds debug and unsigned release outputs. Never commit model weights or personal access tokens.

Third-party notices: GenieX v0.10.0 is a published Maven dependency. Its BSD-3-Clause notice is bundled at assets/licenses/GenieX-BSD-3-Clause.txt. SDK terms: https://www.qualcomm.com/site/terms-of-use . Models are separately downloaded from pinned public origins, not packaged with this app; see runtime/RUNTIME.md for origins, license, sizes and checksums. Experimental entries explicitly forbid running until compatibility is established.

### Experimental MiniCPM runtime

The 0.6 app packages a pinned, independently built ARM64 CPU worker rather than downloading an executable. Select MiniCPM5 2B, verify the runtime on the phone, download the pinned public GGUF, load it, then run the smoke test. The 15B LCO profile is download-only for now: the desktop CPU test found missing alloc-only buffer support in the pinned LES backend. Heavy load is blocked until a verified fix. No GPU/NPU/model compatibility or Android execution is claimed until measured. Sources and build instructions: `experiments/minicpm-omni/`. Large model transfers retain compatible partial bytes with strict HTTP Range validation and verify full size and SHA-256 before installation.

### 0.7 developer workflow (in verification)

The local agent can discover visible app-private files, run bounded literal text search and inspect the latest selected development branch Actions job/step metadata. The user can inspect a selected run and a bounded local-only job log preview. No raw job log is passed to the model. Writes, commits and workflow dispatch continue to require exact one-shot confirmation. The chat preserves scrolling when reviewing older replies. Physical UI, live repository workflow and hardware tests are still required.

### 0.8 task continuation (in verification)

Confirmed changes continue the same task within its original bounded model-call budget. Every subsequent change still requires a separate exact-payload confirmation. Verified host results remain visible even if the follow-up step fails or is stopped. Pending approvals are never replayed across tasks or after expiry.
