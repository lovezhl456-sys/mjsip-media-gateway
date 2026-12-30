#!/usr/bin/env bash
set -euo pipefail

root="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd -P)"
workspace_tools="$(cd "$root/../../.." && pwd -P)/.local-tools"
if [[ -x "$workspace_tools/sipp-3.7.7_1/bin/sipp" ]]; then
  export PATH="$workspace_tools/sipp-3.7.7_1/bin:$PATH"
fi
host="${SIP_TARGET:-127.0.0.1:5070}"
local_ip="${SIPP_LOCAL_IP:-127.0.0.1}"
calls="${SIPP_CALLS:-1}"
rate="${SIPP_RATE:-1}"
parallel="${SIPP_PARALLEL:-1}"
logs="${SIPP_LOG_DIR:-$root/../../.local/sipp}"
mkdir -p "$logs"
scenarios=("$@")
if (( ${#scenarios[@]} == 0 )); then
  scenarios=(options register-rejected unknown-bye unknown-cancel pcmu-dtmf pcma sip-200-retransmission
             cancel-before-answer unsupported-codec unsupported-rtcp-mux unsupported-content-type reinvite-preserves-call
             hold-sendonly cancel-after-answer unsupported-ptime empty-sdp)
fi
failures=0
for scenario in "${scenarios[@]}"; do
  if [[ ! -f "$root/$scenario.xml" ]]; then
    printf 'Unknown scenario: %s\n' "$scenario" >&2
    exit 2
  fi
  if sipp "$host" -i "$local_ip" -mi "$local_ip" -p 0 -mp 32000 -sf "$root/$scenario.xml" \
      -m "$calls" -r "$rate" -l "$parallel" -timeout 10s -timeout_error -nostdin \
      -trace_err -error_file "$logs/$scenario.errors.log" > "$logs/$scenario.log" 2>&1; then
    if [[ "$scenario" != sip-200-retransmission ]] ||
        awk '$3 == "200" && $4 == "<----------" && !seen++ { retrans = $6 } END { exit (retrans >= 1 ? 0 : 1) }' "$logs/$scenario.log"; then
      printf 'PASS %s\n' "$scenario"
      continue
    fi
  fi
  printf 'FAIL %s (%s/%s.log)\n' "$scenario" "$logs" "$scenario" >&2
  failures=$((failures + 1))
done
(( failures == 0 ))
