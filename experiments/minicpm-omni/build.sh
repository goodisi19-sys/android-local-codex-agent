#!/usr/bin/env bash
set -euo pipefail
here=$(cd "$(dirname "$0")" && pwd)
: "${ANDROID_NDK_ROOT:?set Android NDK r27 directory}"
: "${CMAKE_ROOT:?set Android CMake 3.22.1 directory}"
: "${OMNI_SOURCE:?set verified llama.cpp-omni directory}"
: "${OMNI_BUILD:?set isolated output directory}"
abi=${OMNI_TEST_ABI:-arm64-v8a}
case "$abi" in
    arm64-v8a) test_x86=OFF ;;
    x86_64) test_x86=ON ;;
    *) echo "Unsupported ABI" >&2; exit 2 ;;
esac
commit=eefebf4e399a3cc99119cb097d6f4c9e8f329365
if [[ -d "$OMNI_SOURCE/.git" ]]; then
    [[ $(git -C "$OMNI_SOURCE" rev-parse HEAD) == "$commit" ]]
    [[ -z $(git -C "$OMNI_SOURCE" status --porcelain --untracked-files=no) ]]
else
    [[ ${OMNI_SOURCE_ARCHIVE_COMMIT:-} == "$commit" ]] || { echo 'Source archive provenance must be verified and explicit' >&2; exit 1; }
fi
"$CMAKE_ROOT/bin/cmake" -S "$here" -B "$OMNI_BUILD" -G Ninja \
  -DCMAKE_MAKE_PROGRAM="$CMAKE_ROOT/bin/ninja" \
  -DCMAKE_TOOLCHAIN_FILE="$ANDROID_NDK_ROOT/build/cmake/android.toolchain.cmake" \
  -DOMNI_TEST_X86_64="$test_x86" -DANDROID_ABI="$abi" -DANDROID_PLATFORM=android-28 -DANDROID_STL=c++_static \
  -DCMAKE_BUILD_TYPE=Release -DOMNI_SOURCE="$OMNI_SOURCE"
"$CMAKE_ROOT/bin/cmake" --build "$OMNI_BUILD" --target omni-smoke omni-worker -j "${BUILD_JOBS:-2}"
