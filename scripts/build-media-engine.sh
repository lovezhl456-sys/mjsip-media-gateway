#!/usr/bin/env bash
# 完全使用本地来源。模型、独立 DSP 依赖与二进制不进入仓库。
set -euo pipefail
root="$(cd "$(dirname "$0")/.." && pwd -P)"
source "$root/scripts/toolchain.sh"
base="$root/native/media-engine"
export TINY_VAD_DIR="${MJSIP_TINY_VAD_DIR:-$root/../active-call/src/media/vad}"
fvad="${LIBFVAD_SOURCE:?指定固定版本 libfvad 源码路径}"
export CARGO_TARGET_DIR="${CARGO_TARGET_DIR:-$root/target/cargo-media}"
dest="$root/target/classes/native-media"
mkdir -p "$dest"
case "$(uname -s)" in
  Darwin) platform=darwin; flags=(-dynamiclib -Wl,-dead_strip -Wl,-install_name,@rpath/libmjsip_media.dylib); ext=dylib; prefix="${MEDIA_DSP_PREFIX:-/opt/homebrew}" ;;
  Linux) platform=linux; flags=(-shared -fPIC); ext=so; prefix="${MEDIA_DSP_PREFIX:-/usr/local}" ;;
  *) echo '只支持使用 JDK 21 的 macOS、Linux 本机构建' >&2; exit 2 ;;
esac
(
  cd "$TINY_VAD_DIR"
  shasum -a 256 -c "$base/vad.sha256"
)
# 比对实际编译的 C 源码和头文件，无需依赖 libfvad 目录有 Git 元数据。
(
  cd "$fvad"
  fingerprint="$(LC_ALL=C find include src -type f \( -name '*.h' -o -name '*.c' \) |
      LC_ALL=C sort | xargs shasum -a 256 | shasum -a 256 | awk '{print $1}')"
  [[ "$fingerprint" == b803729e05888df453bbf2a56d0f70d5dae28b0e4caf06e182cd24e2eccfb7bc ]] || {
    echo 'libfvad 源码与预期版本不一致，请核对 docs/deployment/optional-media.md' >&2
    exit 2
  }
)
cargo build --manifest-path "$base/Cargo.toml" --release --locked --offline --jobs 4
name="libmjsip_media.$ext"
cc -O3 -fvisibility=hidden "${flags[@]}" -I"$JAVA_HOME/include" -I"$JAVA_HOME/include/$platform" \
    -I"$prefix/include" -I"$fvad/include" -I"$fvad/src" \
    "$base/front.c" "$base/codecs.c" "$root/native/webrtc-vad/jni.c" "$root/native/uplink-denoise/jni.c" \
    "$fvad/src/fvad.c" "$fvad"/src/vad/*.c "$fvad"/src/signal_processing/*.c \
    "$CARGO_TARGET_DIR/release/libmjsip_media_engine.a" \
    "$prefix/lib/libopus.a" "$prefix/lib/libspeexdsp.a" -lm -lpthread -ldl -o "$dest/$name"
(
  cd "$dest"
  shasum -a 256 "$name" | awk '{print $1}' > "$name.sha256"
)
