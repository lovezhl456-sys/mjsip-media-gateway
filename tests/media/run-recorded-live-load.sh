#!/usr/bin/env bash
set -euo pipefail
umask 077

here="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd -P)"
source "$here/../../scripts/toolchain.sh"
artifact="$1"
evidence="$2"
calls="${3:-100}"
seconds="${4:-300}"
short_cps="${5:-20}"
min_port="${6:-35600}"
mkdir -p "$evidence"
run="$(mktemp -d "$evidence/live-load.XXXXXXXX")"
printf '%s\n' "$run"
mkdir "$run/routine-recordings" "$run/review-recordings"
gateway=
provider=
cleanup() {
    if [[ -n "$gateway" ]]; then
        kill "$gateway" 2>/dev/null || true
        wait "$gateway" 2>/dev/null || true
    fi
    if [[ -n "$provider" ]]; then
        kill "$provider" 2>/dev/null || true
        wait "$provider" 2>/dev/null || true
    fi
    python3 -B "$here/finalize_recording_run.py" "$run"
}
trap cleanup EXIT
trap 'exit 130' INT
trap 'exit 143' TERM HUP
export SIP_LOAD_REVIEW_DIRECTORY="$run/review-recordings"
export SIP_LOAD_RECORDING_NAMESPACE="$(python3 -c 'from uuid import uuid4; print(uuid4())')"

read -r sip http < <(python3 - <<'PY'
import socket
with socket.socket(socket.AF_INET, socket.SOCK_DGRAM) as sip, socket.socket() as http:
    sip.bind(("127.0.0.1", 0))
    http.bind(("127.0.0.1", 0))
    print(sip.getsockname()[1], http.getsockname()[1])
PY
)
python3 -B "$here/live_load_fixture.py" "$run/provider.port" > "$run/provider.log" 2> "$run/provider.errors" &
provider=$!
for ((i=0; i<100; i++)); do
    [[ ! -s "$run/provider.port" ]] || break
    sleep 0.05
done

export SPRING_APPLICATION_JSON="$(python3 - "$run/routine-recordings" "$calls" <<'PY'
import json
import os
import sys
from uuid import UUID, uuid5

namespace = UUID(os.environ["SIP_LOAD_RECORDING_NAMESPACE"])
print(json.dumps({"gateway": {"routing": {"routes": {
    "9902": {"mode": "OPENAI_LIVE"}, "9901": {"mode": "EXTERNAL"}
}}, "recording": {"directory": sys.argv[1],
                  "session-ids": ["probe-" + uuid5(namespace, str(i)).hex for i in range(int(sys.argv[2]))]}}}))
PY
)"
OPENAI_API_KEY= OPENAI_LIVE_HTTP_PROXY= OPENAI_LIVE_URL="ws://127.0.0.1:$(cat "$run/provider.port")/v1/live/sessions" \
    RTP_MIN_PORT="$min_port" RTP_MAX_PORT="$((min_port + 259))" MEDIA_SCHEDULER_SHARDS=4 SIP_SIGNALING_SHARDS=4 \
    SIP_PORT="$sip" HTTP_PORT="$http" HTTP_BIND_IP=127.0.0.1 SIP_BIND_IP=127.0.0.1 \
    java -XX:ActiveProcessorCount=8 -Xms256m -Xmx768m -jar "$artifact" > "$run/gateway.log" 2>&1 &
gateway=$!
for ((i=0; i<100; i++)); do
    if curl -fsS --max-time 1 "http://127.0.0.1:$http/actuator/health/readiness" > "$run/readiness.json" 2>/dev/null; then
        break
    fi
    kill -0 "$gateway"
    sleep 0.1
done
curl -fsS --max-time 1 "http://127.0.0.1:$http/healthz" > "$run/health.json"
python3 -B "$here/sip_live_load.py" "$sip" "$http" "$calls" "$seconds" "$short_cps" > "$run/result.log" 2>&1
for ((i=0; i<120; i++)); do
    [[ "$(find "$run/routine-recordings" -name status.json | wc -l | tr -d ' ')" == "$calls" ]] && break
    sleep 0.25
done
