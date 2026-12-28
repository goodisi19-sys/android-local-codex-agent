# Device-equivalent acceptance gates

Target: iQOO Neo 10 Pro+ (V2463A), Snapdragon SM8750, Adreno 830, Hexagon, 12 GB nominal RAM, Android SDK 37. The owner's 25 Dec diagnostic recorded 11,661,385,728 bytes total RAM and 3.27–3.94 GB available. Earlier CPU/GPU Qwen3 4B tests used another app and do **not** prove this app's native inference.

The owner does not want to install intermediate APKs. Run tests in CI/development environments and only call a result a release after all attainable gates and final independent reviews. No emulator can establish Snapdragon-specific Adreno/Hexagon acceleration, thermal behavior, or Android 17 OEM memory management. Report these as unverified, never infer them from an x86 emulator or host inference.

| Gate | Actual evidence at 0.12 | Next evidence |
| --- | --- | --- |
| Android build / signature | Exact commit 705c7e2: 116/116 JVM; lint 0 errors/13 warnings; ARM64 APK verified; compatible debug signature | repeat for every candidate |
| Android UI / host file actions | 4/4 instrumentation on Android x86_64 with synthetic model, including write confirmation, restart persistence, Toybox and clipboard | real-model path and stop/cancel/error tests |
| Model brain | Exact Qwen3 4B Q3_K_S host CPU comparison; not this app's complete execution | pinned model, real LLM server and Android UI via loopback, no synthetic reply; score output and actual tool effects |
| Memory pressure | actual device availability observations from previous app; guard tests replay hypothetical thresholds | record emulator free RAM/load policy, bounded host LLM memory; 2–4 GiB available scenarios; no fabricated thermal or GPU measurements |
| Embedded runtime | APK includes ARM64 native SDK and Omni worker; actual native Android execution unproven | seek compatible ARM64 Android test environment; CPU test before GPU/NPU |
| GPU / NPU | NPU probe implemented, no actual offload evidence | physical-equivalent hardware required; leave unverified if unavailable |
| GitHub build workflow | scoped reads, manual confirmed operations, exact build observation and storage | fake transport tests then controlled disposable repo branch, actual Actions and artifact checks |
| Phone interaction | explicit app launch and one-shot manual preview, sensitive view rejected | confirmed single visible node action with changed-window negatives |
| Full specification | partial features; no full release | independent architecture, security and UI reviews after functional gates |

For a useful CPU analogue, use the same pinned weights (SHA256 and bytes), context and generation budget, cap host threads, observe resident memory, record elapsed wall time and actual tool results. The host runner is not an SM8750 emulator; report model correctness and integration, not equivalent performance. Keep all model assets out of Git and remove expendable weights after testing.

The 4 GiB host limit is a stress case, not a phone memory ceiling. Android reclaims cached pages/processes; use current available/low-memory status rather than permanently excluding a model based on one snapshot. Also test recovered 6–9 GiB and near-full 10.5 GiB policy scenarios. Resource fit never proves runtime compatibility. Official sources: https://developer.android.com/reference/android/app/ActivityManager.MemoryInfo and https://source.android.com/docs/core/perf/lmkd . Android 17 can have additional device-specific per-process limits: https://source.android.com/docs/core/perf/pmgd .
