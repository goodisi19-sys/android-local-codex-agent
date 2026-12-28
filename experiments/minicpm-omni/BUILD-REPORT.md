# Cross-compilation report

- Exact pinned fork `eefebf4e399a3cc99119cb097d6f4c9e8f329365`; source archive SHA256 `5cd402e4a130bff811d55e0540d7831607c1af7aa13bd0bb7f4e82b0246edf4f`.
- NDK r27 27.0.12077973 official checksum verified; CMake 3.22.1 official checksum verified; ARM64-v8a, API28, Release, static C++/ggml/llama, CPU baseline.
- CMake configured, compilation/link completed 194/194 exit 0. No model downloaded and no binary execution performed. On-device load, generation, memory, and speed **not tested**.
- Full native executable size 50006040 bytes, SHA256 `4b5f7932dc1604ddf9c740d97f6934dc7574c3862e12914241c28a4625431f36`.
- `llvm-strip --strip-unneeded` equivalent binary size 3860232 bytes, SHA256 `154d22f6d2fbcfa08c65833234770c376573f14c4ffc711588fbf96f35b7d1e9`.
- `llvm-readelf -h`: ELF64, little endian, DYN/PIE, AArch64, entry 0xE3C20. `-l`: interpreter `/system/bin/linker64`. `-d`: NEEDED libm.so, libdl.so, libc.so only.
- Build artifacts remain in isolated workdir; do not commit them. No main app/Gradle edits.
- Next: deploy no-model smoke via authorized ADB and confirm process init/free. Then run SHA-verified 2B using conservative gate. Review actual device PSS, page faults and token rate before 15B opt-in trial. No auto-run of heavy model.

## Fixed-protocol worker

- Additional pinned upstream common/Jinja build 39/39 completed; final worker incremental build 2/2 completed exit 0. OpenSSL disabled and upstream `httplib_stub.cpp` used. No network operations exposed by worker protocol.
- Full worker executable 93482968 bytes, SHA256 `ba4cff3ca56d523956e3b54a5de72ee0e99f4aa30704d6cf99994dabb1e13048`.
- `llvm-strip --strip-unneeded` worker 5532960 bytes, SHA256 `8cb00e0fe2b2772045a8d109e6be2453ef528163cd5677f6b960e040c28b7b92`.
- `llvm-readelf -h`: ELF64 little endian DYN/PIE AArch64 entry 0x159540. Interpreter `/system/bin/linker64`; NEEDED libm.so, libdl.so, libc.so only.
- Host LCW1 C++ protocol tests succeeded with `-Wall -Wextra -Werror`: request/response, strict UTF-8 including Russian and emoji, invalid/overlong UTF-8, NUL, malformed and oversized frames. ARM64 worker and no-model Jinja probe compiled, not executed on Android. No model weights downloaded.
- Experimental worker remains separate; no main app/Gradle edits by this agent. See WORKER-PROTOCOL.md.
