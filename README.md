# Local Codex (development)

Native Android Kotlin/Compose agent project, independent of NeuroFusion. First vertical slice: chat, loopback OpenAI-compatible API, embedded GenieX CPU adapter, verified Qwen2.5 1.5B model download, bounded workspace tools, GitHub read-only UI + typed REST client, manual screen preview service. Real device inference, model routing and user-executed GitHub mutations remain to be verified; app does not claim support for GPU/NPU or large MoE models. No root required. Do not treat this development branch as a finished release.

Build with JDK 17, Android SDK 35, Gradle 8.10.2. `gradle :app:testDebugUnitTest :app:lintDebug :app:assembleDebug`.
The GitHub workflow builds debug and unsigned release outputs. Never commit model weights or personal access tokens.
