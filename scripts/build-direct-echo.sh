#!/usr/bin/env bash
# 针对同机 9921、9927 的可选构建。只读原版固定提交，不改源码、常驻二进制或原直连引擎。
set -euo pipefail
project="$(cd "$(dirname "$0")/.." && pwd -P)"
source_repo="$(printenv ACTIVE_CALL_ROOT || true)"
if [[ -z "$source_repo" ]]; then source_repo="$project/../active-call";fi
ref=6589106d700c07682a31dc1583c83a03810b5626
test "$(git -C "$source_repo" rev-parse HEAD)" = "$ref" || { echo '请先核对 Active Call 版本与补丁' >&2; exit 1; }
readback=0
if [[ "${1:-}" == --with-readback ]]; then readback=1;shift;fi
test "$#" -eq 1 || { echo '请指定独立的新构建目录' >&2;exit 1; }
dest="$1"
test ! -e "$dest" || { echo '构建目录已存在' >&2; exit 1; }
umask 077
mkdir -p "$dest"
dest="$(cd "$dest" && pwd -P)"
git -C "$source_repo" archive "$ref" Cargo.toml Cargo.lock build.rs src benches examples static fixtures tests features config/fillers.txt | tar -xf - -C "$dest"
# 只复用依赖，不携带其他 Cargo 配置、凭据和发布权限。
mkdir "$dest/cargo"
cp -R "$source_repo/.local/cargo/registry" "$dest/cargo/registry"
export CARGO_HOME="$dest/cargo" CARGO_TARGET_DIR="$dest/target" CARGO_PROFILE_DEV_DEBUG=0
export GIT_CEILING_DIRECTORIES="$(dirname "$dest")"
cd "$dest"
git apply --check "$project/patches/active-call/echo-clock.patch"
git apply "$project/patches/active-call/echo-clock.patch"
if [[ "$readback" == 1 ]]; then
    git apply --check "$project/patches/active-call/readback-seed.patch"
    git apply "$project/patches/active-call/readback-seed.patch"
fi
cargo build --offline --locked --no-default-features -j 4
shasum -a 256 "$dest/target/debug/active-call"
