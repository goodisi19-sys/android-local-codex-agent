# Local model worker: protocol LCW1

This standalone CPU-only Android ARM64 worker is an experiment, not yet integrated or device tested. It reads no external input except trusted launch configuration plus framed chat. It does not execute tools, shell commands, make HTTP requests, read screen data, or infer model file locations from message contents. One model loaded per worker process; the app must unload/stop GenieX and any previous worker first. Destroy and reap this process to cancel a blocked model load or generation; never automatically restart a cancelled action. Fresh bounded llama context per request.

## Launch

```
/path/to/omni-worker --probe
/path/to/omni-worker --serve /trusted/verified/model.gguf 0 2048 4
/path/to/omni-worker --serve /trusted/verified/les-model.gguf 16 512 4
```

Only bank `0` (file mmap) or `16` (MiniCPM5 15B routed-expert LES, model verified) is supported. Never choose 0 for 15B silently. Heavy trial requires actual 2B gate, operator approval, enough available RAM, model hash/length, and 15B telemetry. Worker independently rejects any file whose exact size does not match the selected bank’s pinned model; app remains responsible for SHA256 verification and protection against file replacement. Input context budget 256–4096, heavy <=512. Threads 1–8. Max new tokens 512, heavy <=256. These are bounds, not a proof of adequate memory on the device. Model loaded with mmap enabled, mlock/extra repack disabled, GPU off, predictor off. Actual model GGUF chat template interpreted by upstream Jinja common library, thinking disabled, no declared tools, and no fabricated fallback template. No downloading.

`--probe` emits a ready result with no model load; actual inference is separate. `--serve` emits exactly one initial `ready` frame on model load/template initialization success, or an `error` frame and exit. It retains model and accepts requests serially until stdin EOF. Process exits on ambiguous/malformed framing rather than attempting to resynchronize. A correctly framed request that fails inference returns an error; subsequent request may continue with fresh context. Upstream diagnostics go to stderr (app must drain separately). Protocol stdout should never be mixed with stderr. No token streaming in this version; TTFT is internal first-token measurement, not UI delivery. Stop reasons are `eos`, `token_limit`, `byte_limit`, or `template_stop`. Errors never return private prompt contents. Output is byte-length framed; UTF-8 bytes may end mid-codepoint at a token/byte limit, and clients should decode defensively.

## Request frame (bytes)

```
LCW1\n
<number of messages>\n
<max generated tokens>\n
<role>\n
<UTF-8 byte length>\n
<exact content bytes>\n
... repeated for each message
```

Literal `\n` indicates newline byte (not two characters). The framing newline after content is mandatory and excluded from length. Roles are `system` (optional, first only), `user`, `assistant`. Last message must be `user`. Max 32 messages, 16 KiB/message, 64 KiB total; no NUL bytes. No commands or model identifiers in the frame. Example with one public prompt:

```
LCW1
1
16
user
17
What is 2 plus 2?
```

## Response frame

```
LCW1\n
<ok|error>\n
<reason>\n
<model load ms>\n
<wall generation ms>\n
<first token ms>\n
<input token count>\n
<output token count>\n
<payload byte length>\n
<exact payload bytes>\n
```

Time fields use -1 for unavailable. Read lines with a fixed maximum; read exact payload length (<=64KiB) then newline. First frame of probe or serve follows the same format. `ready` only confirms model load and template compilation, not a generated answer or GPU/NPU status.

## Packaging notes for later app integration

- Never execute a downloaded binary. Bundle the audited ARM64 PIE in the signed APK under `lib/arm64-v8a/liblocalcodex_omni_worker.so` (Android native extraction recognizes `lib*.so`). This is an executable PIE, not a JNI shared library: **do not** call `System.loadLibrary` on it. Android linker interpreter `/system/bin/linker64` and dependencies only Android libc/libm/libdl in baseline smoke, verify worker readelf after build.
- Build with native extraction enabled (AGP `packaging.jniLibs.useLegacyPackaging = true` / effective `android:extractNativeLibs=true`), confirm the APK has a regular executable file under `applicationInfo.nativeLibraryDir`, and launch absolute package-installed path using `ProcessBuilder` argument list. No shell, no copying to app writable directories, no arbitrary executable/path selection, no exported intent accepting model or arguments. Verify final extracted file permissions and actual execution on target Android 17: packaging compatibility is **unproven** until then.
- Start `/.../liblocalcodex_omni_worker.so --probe` before allowing model load. Validate version/magic, timeout, exit status, no stdout contamination, and expected CPU-only label. Use separate reader/writer, drain stderr into bounded non-sensitive diagnostic buffer, enforce max request/response sizes, model startup and generation timeout, terminate/reap on cancellation, screen lifecycle or low-memory signal. Strict app-managed hash checks for model files; no secret credentials in messages/logs. Do not retain raw stderr containing prompt fragments in persistent logs.
- Keep runtime process isolated from GenieX, never call both simultaneously. Android app process should not advertise completed actions based on model output: host validates proposals, obtains required confirmations, determines tool permissions, and executes only supported operations. Worker produces text only.

## Validation

Host framing tests (not Android inference): `g++ -std=c++17 -Wall -Wextra -Werror test_protocol.cpp -o /tmp/lcw-protocol-test && /tmp/lcw-protocol-test`. Cover malformed frame, oversized count/output, disallowed role, missing content/newline, NUL, EOF, multiline, and response bytes. No heavy model weights used on build host.
