#!/usr/bin/env bash
# Test-only build from the existing pinned Omni experiment; never modifies production worker sources.
set -euo pipefail
: "${ANDROID_NDK_ROOT:?}" "${CMAKE_ROOT:?}" "${OMNI_SOURCE:?}" "${OMNI_BUILD:?}" "${EXPERIMENT_SOURCE:?}" "${TEST_ABI:?}"
case "$TEST_ABI" in x86_64|arm64-v8a) ;; *) exit 2 ;; esac
base=$(cd "$(dirname "$0")/../minicpm-omni" && pwd)
# Existing fetch-source.sh checks official commit archive SHA before extracting.
export OMNI_SOURCE
bash "$base/fetch-source.sh"
test "$(cat "$OMNI_SOURCE/.verified-archive-commit")" = eefebf4e399a3cc99119cb097d6f4c9e8f329365
mkdir -p "$EXPERIMENT_SOURCE"
cp "$base/CMakeLists.txt" "$base/worker.cpp" "$base/worker_protocol.h" "$base/smoke.cpp" "$EXPERIMENT_SOURCE/"
python3 - "$EXPERIMENT_SOURCE" <<'PY'
import pathlib,sys
r=pathlib.Path(sys.argv[1])
def replace(file,old,new):
 p=r/file;s=p.read_text();assert s.count(old)==1, f'exact source mismatch: {file}: {old[:80]}';p.write_text(s.replace(old,new))
replace('CMakeLists.txt','if(NOT ANDROID OR NOT ANDROID_ABI STREQUAL "arm64-v8a")\n    message(FATAL_ERROR "Android arm64-v8a only")','if(NOT ANDROID OR (NOT ANDROID_ABI STREQUAL "arm64-v8a" AND NOT ANDROID_ABI STREQUAL "x86_64"))\n    message(FATAL_ERROR "Android test ABI only")')
replace('worker.cpp','    unsigned bank=0, context=0, threads=0;\n    if(argc!=6 || std::strcmp(argv[1],"--serve") || !arg_number(argv[3],bank,16) || (bank!=0 && bank!=16) ||','    unsigned bank=0, context=0, threads=0;\n    const bool qwen4b=argc==6 && !std::strcmp(argv[1],"--serve-qwen4b");\n    if(argc!=6 || (!qwen4b && std::strcmp(argv[1],"--serve")) || !arg_number(argv[3],bank,16) || (bank!=0 && bank!=16) || (qwen4b && bank!=0) ||')
replace('worker.cpp','    const long long expected_size=bank ? 6819610624LL : 1561318368LL;\n    if(stat(argv[2],&st)!=0||!S_ISREG(st.st_mode)||st.st_size!=expected_size){','    const long long expected_size=qwen4b ? 1886997600LL : (bank ? 6819610624LL : 1561318368LL);\n    const char* slash=std::strrchr(argv[2],\'/\');\n    const char* name=slash ? slash+1 : argv[2];\n    if((qwen4b && std::strcmp(name,"Qwen3-4B-Instruct-2507-Q3_K_S.gguf")) || lstat(argv[2],&st)!=0||!S_ISREG(st.st_mode)||st.st_size!=expected_size){')
PY
"$CMAKE_ROOT/bin/cmake" -S "$EXPERIMENT_SOURCE" -B "$OMNI_BUILD" -G Ninja \
 -DCMAKE_MAKE_PROGRAM="$CMAKE_ROOT/bin/ninja" \
 -DCMAKE_TOOLCHAIN_FILE="$ANDROID_NDK_ROOT/build/cmake/android.toolchain.cmake" \
 -DANDROID_ABI="$TEST_ABI" -DANDROID_PLATFORM=android-28 -DANDROID_STL=c++_static \
 -DCMAKE_BUILD_TYPE=Release -DOMNI_SOURCE="$OMNI_SOURCE"
"$CMAKE_ROOT/bin/cmake" --build "$OMNI_BUILD" --target omni-worker -j "${BUILD_JOBS:-2}"
# Same legacy native extraction packaging mechanism as production. Never execute from writable app files.
"$ANDROID_NDK_ROOT/toolchains/llvm/prebuilt/linux-x86_64/bin/llvm-strip" --strip-all "$OMNI_BUILD/omni-worker" -o "$OMNI_BUILD/liblocalcodex_omni_worker.so"
readelf -h "$OMNI_BUILD/liblocalcodex_omni_worker.so"
readelf -l "$OMNI_BUILD/liblocalcodex_omni_worker.so" | grep /system/bin/linker64
case "$TEST_ABI" in
 x86_64) readelf -h "$OMNI_BUILD/liblocalcodex_omni_worker.so" | grep 'Advanced Micro Devices X86-64' ;;
 arm64-v8a) readelf -h "$OMNI_BUILD/liblocalcodex_omni_worker.so" | grep AArch64 ;;
esac
sha256sum "$OMNI_BUILD/liblocalcodex_omni_worker.so"
