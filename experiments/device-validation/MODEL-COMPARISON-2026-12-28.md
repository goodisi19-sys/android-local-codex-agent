# Matched host CPU model evaluation — 28 Dec 2026

Exact test source: commit 15d41042697b5b4c74ea4ae6b0c850a6ee41b26e, Actions run 52325514936, official llama.cpp b11147 x86_64 CPU, 4 threads, greedy, seed 1234, max 512 tokens per turn, no simultaneous loaded models. Model SHA-256 verified before load. Artifact ZIP SHA-256 verified by root.

| Profile | Context | Strict passed | Median generation tokens/s across ten measured responses | Peak RSS (KiB) |
| --- | ---: | ---: | ---: | ---: |
| Qwen3 4B Instruct 2507 Q3_K_S | 2048 | 4/8 | 8.446 | 2,669,160 |
| Qwen3 4B Instruct 2507 Q3_K_S | 4096 | 4/8 | 8.3185 | 2,963,284 |
| Qwen3.5 9B Q4_K_M | 2048 | 5/8 | 4.0245 | 10,895,812 |
| Qwen3.5 9B Q4_K_M | 4096 | 5/8 | 4.006 | 10,960,588 |

4B: arithmetic result correct but not requested number-only format; code structure scorer rejected an extra int type check although the requested input consists of integers; do not label it incorrect on that basis. Logic age order wrong, ball reasoning wrong. 9B: exact arithmetic wrong (101), contradictory professions, wrong blue ball result; code structural pass. Both generated valid write/read plans, correct fixed unknown-value read and confirmed-write continuation in a simulated host tool environment. Neither is reliable for arbitrary logic tasks. 9B's slightly better strict score does not justify its slower decode and memory footprint; do not enable as default or claim Android native support. The 8 GiB cgroup memory.max did not constrain *process RSS* to 8 GiB because file-backed mmap pages may be accounted elsewhere; the measured process high-water mark is the relevant warning. Actual phone availability is dynamic, not capped at 4 GB. Model weights never uploaded.

Report artifact IDs: 18060754924 (4B; archive SHA256 401e0535668c8157ea2c2ccb08290549020b8acb0fc4bb68fcd8fe4ce5aa6c77), 18062298371 (9B; archive SHA256 de1f6e1e8080630228e05254fa799641b68bd28aff0329bc72cacffef818d543). No inference speed or hardware acceleration from this x86 result may be claimed for Snapdragon.

## Actual Android UI + host Qwen3 4B

Commit 61d561254f5bbf12f3619e23e833719d70ab1400, ARM build/lint 134/134 tests; 0 lint errors/13 warnings. Synthetic UI 4/4. Real model UI 52327083473: exact approved file write and stop test succeeded (21.011 s proposal, 10.685 s confirmed continuation, 0.773 s stop). Reading random value failed: expected full identifier `CHECK_8455a2754a88`, actual answer `8455a2754a88`. This is a genuine model fidelity error, not a Compose scroll bug. Added a general host-verified verbatim read result capability and explicit prompt to preserve exact identifiers, without reconstructing the test fixture or weakening the assertion. Re-test on fresh random identifier. Peak 2,258,764 KiB RSS, PSS 2,250,535 KiB (1,849,763 KiB file-backed), actual model server memory metrics, not Android embedded runtime. Report SHA256 d01f77a00543258acba2c9e6e40725ab10f91c7ca5f1e00468302503cf804485.

Second fidelity retry on ddbf3693: 138/138 JVM tests passed; arm packageDebug failed without a detailed cause (no stack trace); synthetic UI passed. Actual model still failed the exact identifier via malformed output. Added a narrow host fast path AFTER the real model selects the exact named workspace file, for explicit single-token value-only requests. The user request must name the same path and ask for only the value without commentary; other actions or multi-line values do not qualify. Only a complete unchanged safe read qualifies. This avoids needless extra inference and exact-string corruption, rather than pretending the model copied it. 32/32 focused JVM tests passed; repeat real UI on random value required.
