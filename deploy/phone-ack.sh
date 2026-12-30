#!/usr/bin/env bash
# 可选的本地承接语。只在部署阶段生成三个固定素材，运行时不访问语音合成服务。
set +x
set -euo pipefail
umask 077
fail() { printf '%s\n' "$1" >&2; exit 2; }
[[ $# == 1 ]] || fail '用法：bash deploy/phone-ack.sh prepare|serve'
dir="${MJSIP_ATD_ACK_DIR:-}"
[[ "$dir" == /* && "$dir" != / && ! -L "$dir" && -d "$dir" && -O "$dir" ]] || fail '请先创建归当前用户所有的独立承接语目录并设置 MJSIP_ATD_ACK_DIR。'
dir="$(cd -P "$dir" && pwd -P)"
root="$(cd -P "$(dirname "${BASH_SOURCE[0]}")/.." && pwd -P)"
[[ "$dir" != "$root" && "$dir" != "$root"/* ]] || fail '模型、素材与口令必须放在仓库外。'
[[ "$(LC_ALL=C ls -ld "$dir" | cut -c1-10)" == drwx------ ]] || fail '请将承接语目录权限设为 700。'
model="$dir/qwen2.5-0.5b-instruct-q4_k_m.gguf"
expected=74a4da8c9fdbcd15bd1f6d01d621410d31c6fc00986f5eb687824e7b93d7a9db
[[ -f "$model" && ! -L "$model" && "$(shasum -a 256 <"$model" | cut -d' ' -f1)" == "$expected" ]] || fail '请检查 0.5B 本地文件和 SHA-256。'
key="$dir/local.key"

prepare_cue() {
    local out="$tmp/$1.pcm" mime bytes
    mime="$(curl -q -fsS --noproxy '*' --max-time 15 --max-filesize 72000 -o "$out" -w '%{content_type}' \
        -H 'Content-Type: application/json' --data "{\"text\":\"$2\",\"lang\":\"zh\",\"speed\":1.0}" \
        http://127.0.0.1:8790/v1/voice/mjsip.tts)"
    bytes="$(wc -c <"$out")"
    [[ "${mime%%;*}" == application/octet-stream ]] && (( bytes>7200 && bytes<=72000 && bytes%2==0 )) || fail '短语合成结果异常。'
}
case "$1" in
    prepare)
        curl -q -fsS --noproxy '*' --max-time 5 http://127.0.0.1:8790/v1/models | jq -e \
            '[.data[]|select(.id=="mjsip.tts")] | length==1 and (.[0] | .external==false and .provider=="mjsip-inference" and .upstream_model=="Kokoro-82M-bf16" and .endpoint=="/v1/voice/mjsip.tts")' \
            >/dev/null || fail '需要已就绪的本地 Kokoro 语音合成。'
        tmp="$(mktemp -d "$dir/.prepare.XXXXXXXX")"
        trap 'rm -f "$tmp"/{think,sort,wait}.pcm "$tmp/local.key"; rmdir "$tmp"' EXIT
        prepare_cue think '我想想。'
        prepare_cue sort '我理一下。'
        prepare_cue wait '稍等。'
        for name in think sort wait; do
            [[ ! -L "$dir/$name.pcm" && ! -d "$dir/$name.pcm" ]] || fail '素材路径异常。'
        done
        if [[ ! -e "$key" && ! -L "$key" ]]; then
            openssl rand -hex 32 >"$tmp/local.key"
            ln "$tmp/local.key" "$key"
        fi
        [[ -f "$key" && ! -L "$key" ]] && grep -Eq '^[a-f0-9]{64}$' "$key" || fail '请检查承接语本地口令文件。'
        for name in think sort wait; do mv -f "$tmp/$name.pcm" "$dir/$name.pcm"; done
        echo '已生成三个 24 kHz 单声道 PCM 素材。'
        ;;
    serve)
        bin="${ATD_LLAMA_SERVER:-}"
        [[ "$bin" == /* && -x "$bin" && -f "$bin" ]] || fail '请设置 ATD_LLAMA_SERVER 为本地 llama-server 的绝对路径。'
        for name in think.pcm sort.pcm wait.pcm local.key; do
            [[ -f "$dir/$name" && ! -L "$dir/$name" && -s "$dir/$name" ]] || fail '请先执行 prepare。'
        done
        [[ "$(wc -c <"$key")" -le 65 ]] && grep -Eq '^[a-f0-9]{64}$' "$key" || fail '口令文件异常。'
        exec env -i PATH=/usr/bin:/bin HOME="$HOME" "$bin" -m "$model" -a phone-ack-05b \
          --host 127.0.0.1 --port 19382 -c 512 -np 1 -ngl 0 --device none --fit off \
          --no-op-offload --no-kv-offload -t 3 -tb 3 --no-ui --no-slots --no-agent --log-disable --api-key-file "$key"
        ;;
    *) fail '用法：bash deploy/phone-ack.sh prepare|serve' ;;
esac
