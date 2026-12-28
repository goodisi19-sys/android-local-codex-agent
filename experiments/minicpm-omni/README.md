# Experimental MiniCPM5 llama.cpp-omni Android ARM64 worker

**Not integrated into Local Codex.** No model downloads, GPU/NPU acceleration, performance claims, or physical-device results. A fresh standalone process isolates this fork from the GenieX native runtime. This is a CPU baseline, deliberately disables KleidiAI/OpenMP/Vulkan to avoid optional dependencies and simplify proof of compatibility; optimization is separate.

## Provenance

- OpenBMB Android demo https://github.com/OpenBMB/MiniCPM-V-Apps/releases/tag/v2.6 official 39 MB demo APK; public main code tree `08f5595adb95babaa63a4e23ee9aac4e417dd949` pins `tc-mb/llama.cpp-omni` to `eefebf4e399a3cc99119cb097d6f4c9e8f329365`. This experiment builds only the fork and original smoke source, not the demo. Demo and fork MIT; see LICENSE.llama.cpp-omni. Include third-party dependency notices for any production distribution.
- Fork archive SHA256 `5cd402e4a130bff811d55e0540d7831607c1af7aa13bd0bb7f4e82b0246edf4f` observed from HTTPS codeload for the pinned commit. `fetch-source.sh` checks it before extraction; no floating HEAD. No model weights included.
- Android SDK repository metadata official Linux NDK r27 27.0.12077973: 663957918 bytes, SHA1 `5e5cd517bdb98d7e0faf2c494a3041291e71bdcc`; CMake 3.22.1: 22308647 bytes, SHA1 `fd0a48b4a758310df8c7aa51f59840ed48fe7ed8`. Install using Android SDK manager or verify downloaded official archives. NDK CMake ARM64 cross toolchain.

```
export OMNI_SOURCE=/absolute/empty/workdir/src
./fetch-source.sh
export OMNI_SOURCE_ARCHIVE_COMMIT=eefebf4e399a3cc99119cb097d6f4c9e8f329365
export ANDROID_NDK_ROOT=/absolute/ndk/27.0.12077973
export CMAKE_ROOT=/absolute/cmake/3.22.1
export OMNI_BUILD=/absolute/workdir/build
./build.sh
```

Run `adb` smoke only on explicitly authorized ARM64 device. No connected device is assumed. The first run calls backend init/free without the model. The second runs a short greedy continuation (not structured chat evaluation):

```
ANDROID_SERIAL=... OMNI_BINARY="$OMNI_BUILD/omni-smoke" ./smoke-device.sh
ANDROID_SERIAL=... OMNI_BINARY="$OMNI_BUILD/omni-smoke" ./smoke-device.sh /sdcard/Download/MiniCPM5-2B-Q4_K_M.gguf
```

2B official Apache-2.0 model: https://huggingface.co/openbmb/MiniCPM5-2B-GGUF/blob/main/MiniCPM5-2B-Q4_K_M.gguf ; revision `8ad02b786ab81e33d465e1c80562640c55ab2877`, arch `llama`; size 1561318368 bytes; SHA256 `ec2d5801640099e97d8d7e8003ad4d81f336e757811f03a26173dddf386602fd`. Script validates size/hash, checks ~4GB MemAvailable before model launch, and logs pre/post free RAM. Device tests should also capture actual PSS/RSS, major faults, thermal, TTFT/decode speed, cancellations and any low-memory kill. Use bounded context and unload GenieX first; 4GB availability is a gate, not a proof.

## 15B and Qwen4 blockers

Official model card https://huggingface.co/openbmb/MiniCPM5-15B-A2.5B-Q3_gud-LCO-GGUF/blob/main/README.md lists `MiniCPM5-15B-A2_5B-Q3_gud-LCO.gguf` Apache-2.0; release says 6.75 GiB, but authoritative HF raw LFS and ModelScope APIs independently agree on **6819610624 bytes** and SHA256 `eaf2ebe86871055a18785b2dc2ab57879db6da36bf6d01bf0a5742aef5870e17` (6.35 GiB). Revision `14ca103cf45a13b7d4bc0be0bf1958e907a40821`, architecture `minicpm5_moe`. Do not run until RAM preflight is designed from actual 2B measurements. `smoke.cpp` has explicit experimental `bank=16` option only for a separately verified LES layout, guarded by explicit heavy-test flags and conservative 5,000,000 KiB MemAvailable check in device script. Fork `src/llama-model.cpp` requires bank >= `n_expert_used` and logs actual resident slot bytes; official model card specifies 16 routed + 1 shared experts; 16 is the smallest admissible bank, not a proof of optimality. In official Android catalog bank 0 means file mmap rather than streaming, despite LES format. Production worker needs memory-pressure protection, cancellation, app-owned file descriptors/process lifecycle, and per-inference telemetry, with no simultaneous GenieX runtime and no automatic fallback to mmap for 15B.

Qwen4-35B-A3B Q2_K weighs ~27.9GB across three shards; does not fit memory just because 3B active. This fork limits LES to `QWEN35MOE` and `MINICPM5_MOE` (src/llama-model.cpp), so **not** Qwen4 expert offloading. Main GenieX 0.10.0 APK native symbols indicate Qwen4 graph/PLE architecture present, per parent inspection, but no exposed expert-bank/mmap controls; not a working performance or memory claim. Separate Qwen4 benchmark of stock runtime only after verified shard metadata and device resource gates.

Only **after** the 2B physical device test is reviewed and approved, the 15B experiment may be attempted with the verified file already present and GenieX unloaded:

```
OMNI_HEAVY_APPROVED=1 OMNI_2B_DEVICE_GATE_PASSED=1 ANDROID_SERIAL=... OMNI_BINARY="$OMNI_BUILD/omni-smoke" ./smoke-device.sh /sdcard/Download/MiniCPM5-15B-A2_5B-Q3_gud-LCO.gguf --experimental-les
```
The env flags represent operator confirmation, not automated evidence. The 5GB headroom requirement is intentionally conservative pending measurements; user-reported 3–4GB availability would fail this guard.

## Fixed-protocol worker

`./build.sh` also builds `omni-worker`, an executable process with real model Jinja chat templating, trusted model/bank arguments, bounded length-prefixed chat messages over stdin/stdout, and no tools/shell commands in its protocol. See `WORKER-PROTOCOL.md` for exact framing and APK packaging requirements. The optional worker remains unintegrated in this experiment; probe and model execution must be verified on the Android device, with no simultaneous GenieX runtime.
