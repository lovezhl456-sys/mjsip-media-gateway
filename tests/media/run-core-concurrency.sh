#!/usr/bin/env bash
set -euo pipefail

root="$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd -P)"
source "$root/scripts/toolchain.sh"
jar="${GATEWAY_JAR:-$root/target/mjsip-media-gateway-0.1.0-SNAPSHOT.jar}"
mode="${1:-quick}"
case "$mode" in
  quick|isolation|full) ;;
  *) printf 'Usage: %s [quick|isolation|full]\n' "$0" >&2; exit 2 ;;
esac

log_root="${MEDIA_CONCURRENCY_LOG_ROOT:-$root/.local/media-concurrency}"
mkdir -p "$log_root"
run="$(mktemp -d "$log_root/run.XXXXXXXX")"
runtime="$(mktemp -d "$run/runtime.XXXXXXXX")"
trap 'rm -rf -- "$runtime"' EXIT
printf 'Media Core concurrency logs: %s\n' "$run"

(cd "$runtime" && unzip -q "$jar" 'BOOT-INF/lib/*.jar' 'BOOT-INF/classes/*')
cp="$runtime:$runtime/BOOT-INF/classes:$runtime/BOOT-INF/lib/*"
javac -cp "$cp" -d "$runtime" "$root/tests/media/MediaCoreConcurrencyProbe.java"
shasum -a 256 "$jar" > "$run/artifact.sha256"

status=0
probe() {
  local name=$1
  local cpu=$2
  shift 2
  local options=()
  if [[ -n "$cpu" ]]; then options+=("-XX:ActiveProcessorCount=$cpu"); fi
  local log="$run/$name.log"
  printf 'BEGIN %s %s\n' "$name" "$(date -u +%FT%TZ)"
  if java -Xms256m -Xmx768m ${options[@]+"${options[@]}"} -Dmedia.recordings="$run/$name-audio" -cp "$cp" \
      com.remond.speechgateway.media.MediaCoreConcurrencyProbe "$@" > "$log" 2>&1; then
    printf 'PASS %s\n' "$name"
  else
    printf 'FAIL %s (%s)\n' "$name" "$log" >&2
    status=1
  fi
  awk '/^(SHARDS|RESULT|ISOLATION|STOP|CRITICAL|CPU|RESOURCES)/ {print}' "$log"
}

case "$mode" in
  quick)
    probe critical-1 1 critical
    for cpu in 1 2 4 10; do
      probe "selector-$cpu" "$cpu" 24 1 6
    done
    for shards in 1 4; do
      for calls in 24 96 160; do
        probe "smoke-$shards-$calls" "" "$calls" "$shards" 8
      done
    done
    ;;
  isolation)
    for shards in 1 4; do
      probe "isolation-$shards" "" 8 "$shards" 34 30
    done
    ;;
  full)
    for calls in 24 96 160; do
      seconds=300
      if (( calls == 160 )); then seconds=1800; fi
      for shards in 1 4; do
        probe "soak-$shards-$calls" "" "$calls" "$shards" "$seconds"
      done
    done
    ;;
esac
exit "$status"
