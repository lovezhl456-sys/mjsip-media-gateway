#!/usr/bin/env bash
# 仅本机单槽判轮。独立密钥、独立进程，不接收或继承回答供应商配置。
set +x
set -euo pipefail
umask 077
fail() { printf '%s\n' "$*" >&2; exit 2; }
[[ $# == 1 && ( "$1" == prepare || "$1" == serve ) ]] || fail '用法 bash deploy/phone-ten.sh prepare|serve'
root="$(cd -P "$(dirname "${BASH_SOURCE[0]}")/.." && pwd -P)"
dir="${MJSIP_ATD_TEN_DIR:-}"
[[ "$dir" = /* && -d "$dir" && ! -L "$dir" && -O "$dir" ]] || fail '请设置当前用户的独立模型目录 MJSIP_ATD_TEN_DIR'
dir="$(cd -P "$dir" && pwd -P)"
[[ "$dir" != "$root" && "$dir" != "$root"/* ]] || fail '模型目录必须在代码仓库外'
[[ "$(LC_ALL=C ls -ld "$dir" | cut -c1-10)" == drwx------ ]] || fail '请将模型目录权限设为 700'
model="$dir/TEN_Turn_Detection-q4_k_m.gguf"
digest=ae0c14af2f9e4b4589c9877ec0cc3df90489464c3fae467dca2eeb4eabd014bc
[[ -f "$model" && ! -L "$model" && -O "$model" ]] || fail '缺少 Q4_K_M 权重'
[[ "$(shasum -a 256 < "$model" | cut -d' ' -f1)" == "$digest" ]] || fail 'TEN Q4_K_M 权重摘要不符'
key="$dir/ten.key"
if [[ "$1" == prepare && ! -e "$key" && ! -L "$key" ]]; then
    (set -C; openssl rand -hex 32 > "$key")
fi
[[ -f "$key" && ! -L "$key" && -O "$key" && "$(LC_ALL=C ls -l "$key" | cut -c1-10)" == -rw------- ]] || fail '需要本人可读写的 ten.key，请先执行 prepare'
[[ "$(wc -c < "$key")" -eq 65 ]] && LC_ALL=C grep -Eq '^[0-9a-f]{64}$' "$key" || fail '判轮密钥格式无效'
if [[ "$1" == prepare ]]; then echo '模型与独立本机口令已就绪'; exit 0; fi
port="${MJSIP_ATD_TEN_PORT:-19384}"
[[ "$port" =~ ^[1-9][0-9]{3,4}$ && "$port" -ge 1024 && "$port" -le 65535 ]] || fail '请核对判轮端口'
bin="${ATD_LLAMA_SERVER:-}"
[[ "$bin" = /* && -f "$bin" && -x "$bin" ]] || fail '请提供本机 llama-server 的绝对路径'
case "${MJSIP_ATD_TEN_DEVICE:-auto}" in
  auto) args=(-ngl 99) ;;
  cpu) args=(-ngl 0 --device none --no-op-offload --no-kv-offload) ;;
  *) fail '推理设备只支持 auto 和 cpu' ;;
esac
exec env -i HOME="$HOME" PATH=/usr/bin:/bin "$bin" --offline -m "$model" -a ten-turn-q4 \
  --host 127.0.0.1 --port "$port" --api-key-file "$key" --fit off -c 512 -np 1 \
  -t 4 -tb 4 --cache-ram 0 --no-context-shift --no-ui --no-slots --no-agent --log-disable "${args[@]}"
