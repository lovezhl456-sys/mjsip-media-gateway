#!/usr/bin/env bash
set -euo pipefail
root="$(cd "$(dirname "$0")/.." && pwd -P)"
source "$root/scripts/toolchain.sh"
[[ "$(uname -s)" == Darwin && "$(uname -m)" == arm64 ]] || { echo '此构建入口仅支持 macOS arm64' >&2; exit 1; }
: "${JAVA_HOME:?请指定 JDK 21 的 JAVA_HOME}"
native="$root/native/uplink-denoise"
build="$root/target/native"
cargo build --locked --release --manifest-path "$native/Cargo.toml" --target-dir "$build"
cc -O2 -dynamiclib -I"$JAVA_HOME/include" -I"$JAVA_HOME/include/darwin" "$native/jni.c" \
  "$build/release/libmjsip_uplink_denoise.a" -o "$root/target/libmjsip_uplink_denoise.dylib"
