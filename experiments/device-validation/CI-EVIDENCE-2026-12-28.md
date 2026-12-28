# Independent integration evidence — 28 December 2026

The accepted development checkpoint before the final robustness changes is `e8190cf38d2f4e80d84c26a7f632d0e81c155047` (tree `dc6c9631ca201645050739eeca8b2119e90fc834`). These are tests of exact commits, not a physical phone certification.

| Test | Result | Run / evidence ZIP SHA-256 |
| --- | --- | --- |
| ARM64 Android build, JVM tests and lint | 158/158, 0 ignored; 0 lint errors, 13 warnings; APKs built | 52335331109 / `2420b47e14223606275d9e3000a5bd8b684b75861dc49767704070bc3f4072e6` |
| Android synthetic UI | 4/4 | 52335331180 / `6a985d0f921f02f9971f6917bd2a7f1950c129a25e59171b96bf10da6061eb46` |
| Real Qwen3 4B model + Android UI | 2/2; write proposal 36.196s, approved completion 15.613s, previously unseen exact value 10.350s, stop acknowledgement 0.529s | 52335331131 / `6a242a89ffa5c8206d59181b665f785d1ff9c10362011370f80c6743c618a148` |
| Read-only live GitHub snapshot | PASS: exact triggering ref and independent README blob identity; preview without publish, revocation, exact approval, second snapshot same commit plus prior local edit preserved | 52336253367; exact `02528b415dabaa34bb499c083822b7bab1084fab` |

The Qwen model used the pinned 1,886,997,600-byte Q3_K_S weights, actual llama.cpp host CPU server via ADB reverse and the actual Android app UI. Android's execution and real tool effects were tested; this does not prove embedded GenieX model loading or Snapdragon speed. GitHub snapshot test ran the production JVM client with ephemeral read-only CI token, not a physical phone or user PAT; same-head update only, changed-head simulated tests separate. No claim of full git clone/pull/merge.

## Native execution feasibility

- Separate `dev/arm-host-preflight/0.13` exact `42384182a06ca0884c22d732a55c497576126aa1`, run 52336266750: actual Linux aarch64 runner has **no `/dev/kvm`**. Official SDK metadata for Linux lists x64-host emulator, not ARM64-host. No Cuttlefish/system-image downloads attempted on this host.
- Separate `dev/native-arm64/0.13` exact `9b1a7a8b242510c7625afe743c47677a75bb4a2d`, run 52336698061: genuine API35 Google x86 emulator reported `x86_64,arm64-v8a` and a nonzero native bridge. Installed the actual non-smoke ARM64 APK with `adb install --abi arm64-v8a`; `primaryCpuAbi=arm64-v8a`; instrumentation checked AArch64 ELF headers and successfully called real GenieX JNI v0.10.0. **CPU model plugin registration failed**: real SDK reported the translated CPU lacks required features (would trap illegal instruction); `libOpenCL.so` is absent in the emulator namespace, llama_cpp plugin failed to load, version empty. The pinned small model was intentionally NOT downloaded or run because preflight failed. Evidence archive SHA-256 `7f265c913699937d41906b4f831710505d5a29e86e16e54f40d46d6873c0f48d`. No feature checks were bypassed, no attempt to impersonate Snapdragon. Actual embedded inference, Adreno, HTP remain unverified in this app; earlier genuine device test was a separate application. Do not equate packaging/JNI version with functional runtime.

## Accessibility

Isolated API35 fixture: earlier attempts confirmed service binding but timed out on `isAccessibilityButtonAvailable`; no action passed. Run 52336275394 at `52bdfb7f3225ef449d88665d93b33e4795080ad4` found an independent fixture-label mismatch before availability check: actual Activity displayed and XML had `DETAILS`, expected `Details` due default Android Button all-caps. Evidence ZIP SHA-256 `ac4db2da34cb0c2d136364af15f94ce1973aebba6a691796407685e1c1665db6`. Test-only `setAllCaps(false)` correction at `465bd952dcc26f0487c047f7c78a8198e086d241`, run 52337758277, pending. No permission/security change, no fabricated callback, no proof of actual click yet.

Result of `465bd952` run 52337758277: failed 4/4 in setup before any click; fixture label fixed and active foreground verified, exact service enabled and bound, AppOps allowed, requestA11yBtn=true, system navigation bar present, target correct, but live `available=false` and button bounds null even after ordinary fixture nav transition. Evidence ZIP SHA-256 `f9b8658f5bac048e380259a0128274ce25887b469069671664f4fe3ece52a1dd`. This capability is experimental and unverified, not a passed interaction test. No speculative override of availability.
