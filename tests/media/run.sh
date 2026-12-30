#!/usr/bin/env bash
set -euo pipefail

root="$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd -P)"
source "$root/scripts/toolchain.sh"
jar="${GATEWAY_JAR:-$root/target/mjsip-media-gateway-0.1.0-SNAPSHOT.jar}"
log_root="$root/.local/media"
mkdir -p "$log_root"
run_dir="$(mktemp -d "$log_root/run.XXXXXXXX")"
printf 'Media logs: %s\n' "$run_dir"
fixture_pid=
gateway_pid=
cleanup() {
  if [[ -n "$gateway_pid" ]]; then kill "$gateway_pid" 2>/dev/null || true; wait "$gateway_pid" 2>/dev/null || true; fi
  if [[ -n "$fixture_pid" ]]; then kill "$fixture_pid" 2>/dev/null || true; wait "$fixture_pid" 2>/dev/null || true; fi
}
trap cleanup EXIT
[[ -f "$jar" ]] || { printf 'Build the gateway first. Missing %s\n' "$jar" >&2; exit 1; }
expanded=0
if [[ "${1:-}" == --expanded ]]; then
  expanded=1
  shift
fi
modes=("$@")
if (( ${#modes[@]} == 0 )); then modes=(cascade realtime); fi
for mode in "${modes[@]}"; do
  case "$mode" in
    cascade|realtime) fixture_script=provider_fixture.py; probe_script=rtp_probe.py ;;
    moss-realtime) fixture_script=moss_fixture.py; probe_script=moss_probe.py ;;
    moss-interpret) fixture_script=moss_fixture.py; probe_script=moss_interpret_probe.py ;;
    streaming-cascade) fixture_script=streaming_fixture.py; probe_script=streaming_probe.py ;;
    openai-live) fixture_script=live_fixture.py; probe_script=live_probe.py ;;
    openai-live-client) fixture_script=live_client_fixture.py; probe_script=live_client_probe.py ;;
    *) exit 2 ;;
  esac
  rm -f "$run_dir/port"
  python3 "$root/tests/media/$fixture_script" "$run_dir/port" > "$run_dir/$mode-provider.log" 2>&1 &
  fixture_pid=$!
  for (( attempt=0; attempt<100; attempt++ )); do
    [[ -s "$run_dir/port" ]] && break
    kill -0 "$fixture_pid" || exit 1
    sleep 0.05
  done
  fixture_port="$(cat "$run_dir/port")"
  read -r sip_port http_port < <(python3 - <<'PY'
import socket
with socket.socket(socket.AF_INET, socket.SOCK_DGRAM) as udp, socket.socket() as tcp:
    udp.bind(("127.0.0.1", 0))
    tcp.bind(("127.0.0.1", 0))
    print(udp.getsockname()[1], tcp.getsockname()[1])
PY
)
  probe_port="$sip_port"
  if [[ -n "${SWITCH_SIP_PORT:-}" ]]; then
    sip_port="${SWITCH_GATEWAY_PORT:?Set the FreeSWITCH bridge destination port}"
    probe_port="$SWITCH_SIP_PORT"
  fi
  keepalive=false
  # 代理回环由上层显式启用保活。直连及普通转码仍使用各自的默认值。
  if [[ -n "${SWITCH_SIP_PORT:-}" && -z "${SWITCH_TRANSCODE_EXTENSION:-}" ]]; then
    keepalive="${RTP_IDLE_KEEPALIVE:-false}"
  fi
  if [[ "$mode" == openai-live-client ]]; then keepalive=true; fi
  printf 'Media mode=%s RTP_IDLE_KEEPALIVE=%s\n' "$mode" "$keepalive"
  HTTP_BIND_IP=127.0.0.1 SIP_BIND_IP=127.0.0.1 SIP_ADVERTISE_IP=127.0.0.1 \
    RTP_BIND_IP=127.0.0.1 RTP_ADVERTISE_IP=127.0.0.1 RTP_IDLE_KEEPALIVE="$keepalive" \
    HTTP_PORT="$http_port" SIP_PORT="$sip_port" SIP_ANSWER_DELAY_MS=0 \
    SPEECH_MODE="$mode" SPEECH_API_BASE="http://127.0.0.1:$fixture_port/v1" \
    SPEECH_REALTIME_URL="ws://127.0.0.1:$fixture_port/v1/realtime" \
    OPENAI_LIVE_URL="ws://127.0.0.1:$fixture_port/v1/live/sessions" \
    SPEECH_REPLY_URL= SPEECH_API_KEY= OPENAI_API_KEY= \
    MOSS_REALTIME_URL="ws://127.0.0.1:$fixture_port/v1/realtime" MOSS_API_KEY=fixture-moss \
    MOSS_INTERPRET_URL="ws://127.0.0.1:$fixture_port/v1/realtime/interpret" \
    MOSS_MODEL=moss-live-1.0 MOSS_MAX_CONNECTIONS=3 MOSS_VOICE_ID=fixture-voice \
    MOSS_PERSONA_NAME=电话助手 MOSS_PERSONA_PROMPT=做简短的电话测试 MOSS_INSTRUCTIONS=中文回答 \
    TENCENT_ASR_URL="ws://127.0.0.1:$fixture_port/asr" TENCENT_ASR_APP_ID=12345 \
    TENCENT_ASR_SECRET_ID=fixture-tencent-id TENCENT_ASR_SECRET_KEY=fixture-tencent-secret \
    ALIYUN_NLS_URL="ws://127.0.0.1:$fixture_port/tts" ALIYUN_NLS_APP_KEY=fixture-app ALIYUN_NLS_VOICE=xiaoyun \
    ALIYUN_NLS_TOKEN_URL="http://127.0.0.1:$fixture_port/" ALIYUN_AK_ID=fixture-aliyun-id \
    ALIYUN_AK_SECRET=fixture-aliyun-secret SPEECH_REPLY_RPC_TOKEN=local-fixture \
    SPEECH_REPLY_RPC_BASE="http://127.0.0.1:$fixture_port" \
    java -jar "$jar" > "$run_dir/$mode.log" 2>&1 &
  gateway_pid=$!
  ready=0
  for (( attempt=0; attempt<150; attempt++ )); do
    if curl --fail -s --max-time 1 "http://127.0.0.1:$http_port/healthz" >/dev/null; then ready=1; break; fi
    kill -0 "$gateway_pid" || break
    sleep 0.1
  done
  if (( ready == 0 )); then
    printf 'Gateway did not start. See %s/%s.log\n' "$run_dir" "$mode" >&2
    exit 1
  fi
  probe=(python3 -B "$root/tests/media/$probe_script")
  if (( expanded )); then probe+=(--expanded); fi
  if [[ -n "${SWITCH_SIP_PORT:-}" ]]; then probe+=(--through-switch); fi
  if [[ "$mode" == cascade || "$mode" == realtime ]]; then
    if [[ -n "${SWITCH_TRANSCODE_EXTENSION:-}" ]]; then
      probe+=(--transcode-extension "$SWITCH_TRANSCODE_EXTENSION")
    fi
  fi
  probe+=("$probe_port" "$http_port" "$fixture_port")
  if [[ "$mode" == cascade || "$mode" == realtime ]]; then probe+=("$mode"); fi
  "${probe[@]}" 2>&1 | tee "$run_dir/$mode.results.log"
  kill "$gateway_pid" 2>/dev/null || true
  wait "$gateway_pid" || true
  gateway_pid=
  kill "$fixture_pid" 2>/dev/null || true
  wait "$fixture_pid" || true
  fixture_pid=
done
