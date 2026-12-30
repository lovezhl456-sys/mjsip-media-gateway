#!/usr/bin/env bash
set -euo pipefail
root="$(cd "$(dirname "$0")/.." && pwd -P)"
source "$root/scripts/toolchain.sh"
: "${JAVA_HOME:?需要 JDK 21}"
src="${1:?指定已核验的 libfvad 源码根目录}"
[[ -f "$src/include/fvad.h" && -f "$src/src/fvad.c" ]] || exit 2
case "$(uname -s)" in
  Darwin) platform=darwin; flags=(-dynamiclib); ext=dylib ;;
  Linux) platform=linux; flags=(-shared -fPIC); ext=so ;;
  *) echo '需要 macOS 或 Linux' >&2; exit 2 ;;
esac
mkdir -p "$root/target"
cc -O2 -fvisibility=hidden "${flags[@]}" -I"$JAVA_HOME/include" -I"$JAVA_HOME/include/$platform" \
  -I"$src/include" -I"$src/src" "$root/native/webrtc-vad/jni.c" "$src/src/fvad.c" \
  "$src"/src/vad/*.c "$src"/src/signal_processing/*.c -o "$root/target/libmjsip_vad.$ext"
