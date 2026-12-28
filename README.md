# Local Codex (development)

Native Android Kotlin/Compose agent project, independent of NeuroFusion. First vertical slice: chat, loopback OpenAI-compatible API, embedded GenieX CPU adapter, verified Qwen2.5 1.5B model download, bounded workspace tools, GitHub read-only UI + typed REST client, manual screen preview service. Real device inference, model routing and user-executed GitHub mutations remain to be verified; app does not claim support for GPU/NPU or large MoE models. No root required. Do not treat this development branch as a finished release.

Build with JDK 17, Android SDK 35, Gradle 8.10.2. `gradle :app:testDebugUnitTest :app:lintDebug :app:assembleDebug`.
The GitHub workflow builds debug and unsigned release outputs. Never commit model weights or personal access tokens.

Third-party notices: GenieX v0.10.0 is a published Maven dependency. Its BSD-3-Clause notice is bundled at assets/licenses/GenieX-BSD-3-Clause.txt. SDK terms: https://www.qualcomm.com/site/terms-of-use . Models are separately downloaded from pinned public origins, not packaged with this app; see runtime/RUNTIME.md for origins, license, sizes and checksums. Experimental entries explicitly forbid running until compatibility is established.
