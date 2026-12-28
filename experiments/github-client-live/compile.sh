#!/usr/bin/env bash
set -euo pipefail
# No token needed to compile, and no new Android/native dependencies.
if [[ -n "${LOCAL_CODEX_GRADLE_LIB:-}" ]]; then
  lib="$LOCAL_CODEX_GRADLE_LIB"
else
  lib="$(dirname "$(dirname "$(readlink -f "$(command -v gradle)")")")/lib"
fi
test -f "$lib/kotlin-compiler-embeddable-1.9.24.jar"
out="${1:?output directory required}"
mkdir -p "$out"
mapfile -t sources < <(find app/src/main/java/io/localcodex/agent/github -name '*.kt' ! -name AndroidKeystoreTokenStore.kt | sort)
java -cp "$lib/*" org.jetbrains.kotlin.cli.jvm.K2JVMCompiler \
  -no-stdlib -no-reflect -jvm-target 17 \
  -cp "$lib/kotlin-stdlib-1.9.24.jar:$lib/annotations-24.0.1.jar" \
  -d "$out" app/src/main/java/io/localcodex/agent/core/*.kt "${sources[@]}" experiments/github-client-live/LiveGitHubClient.kt
printf '%s\n' "$lib/kotlin-stdlib-1.9.24.jar" > "$out/runtime-classpath.txt"
