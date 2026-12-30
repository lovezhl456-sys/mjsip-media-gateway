#!/usr/bin/env bash
set -euo pipefail

root="$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd -P)"
proxy_media=false
transcode_extension=9901
if [[ "${1:-}" == --proxy-media ]]; then
  proxy_media=true
  transcode_extension=
  export RTP_IDLE_KEEPALIVE=true
  shift
fi
fs_bin="${FREESWITCH_BIN:-$(command -v freeswitch)}"
fs_cli="${FREESWITCH_CLI:-$(command -v fs_cli)}"
module_dir="${FREESWITCH_MODULE_DIR:-$(dirname "$fs_bin")/../lib/freeswitch/mod}"
for module in mod_sofia mod_dialplan_xml mod_dptools mod_event_socket mod_logfile; do
  [[ -f "$module_dir/$module.so" ]] || { printf 'Missing FreeSWITCH module %s in %s\n' "$module" "$module_dir" >&2; exit 1; }
done
mkdir -p "$root/.local/freeswitch"
lab="$(mktemp -d "$root/.local/freeswitch/run.XXXXXXXX")"
mkdir -p "$lab"/{conf,log,run,db,storage}
# FreeSWITCH on macOS opens its built-in PCM and timer modules from base/lib.
if [[ "$(uname -s)" == Darwin ]]; then
  switch_lib="$(cd "$module_dir/../.." && pwd -P)/libfreeswitch.dylib"
  [[ -f "$switch_lib" ]] || { printf 'Missing %s\n' "$switch_lib" >&2; exit 1; }
  mkdir -p "$lab/lib"
  ln -s "$switch_lib" "$lab/lib/libfreeswitch.dylib"
fi
read -r sip_port gateway_port event_port < <(python3 - <<'PY'
import socket
with socket.socket(socket.AF_INET, socket.SOCK_DGRAM) as a, socket.socket(socket.AF_INET, socket.SOCK_DGRAM) as b, socket.socket() as c:
    for item in (a, b, c):
        item.bind(("127.0.0.1", 0))
    print(*(item.getsockname()[1] for item in (a, b, c)))
PY
)
event_password="$(python3 -c 'import secrets; print(secrets.token_hex(12))')"
python3 - "$root" "$lab" "$sip_port" "$gateway_port" "$event_port" "$event_password" "$proxy_media" "$transcode_extension" <<'PY'
from copy import deepcopy
from pathlib import Path
import sys
import xml.etree.ElementTree as ET
root, lab, sip, gateway, event, password, proxy_media, transcode_extension = sys.argv[1:]
extension = ET.parse(Path(root) / "examples/freeswitch/dialplan-speech-gateway.xml").getroot().find("extension")
condition = extension.find("condition")
for index, row in enumerate(list(condition)):
    if row.get("application") == "bridge":
        row.set("data", row.get("data").replace("127.0.0.1:5070", f"127.0.0.1:{gateway}"))
        if proxy_media == "true":
            condition.insert(index, ET.Element("action", application="set", data="proxy_media=true"))
        break
extensions = [extension]
if transcode_extension:
    transcode = deepcopy(extension)
    transcode.set("name", "speech-gateway-transcode-test")
    condition = transcode.find("condition")
    condition.set("expression", f"^{transcode_extension}$")
    condition.insert(index, ET.Element("action", application="export", data="nolocal:absolute_codec_string=PCMU"))
    extensions.append(transcode)
dialplan = "\n    ".join(ET.tostring(row, encoding="unicode") for row in extensions)
switch = f"""<document type="freeswitch/xml">
  <section name="configuration">
    <configuration name="switch.conf"><settings>
      <param name="max-sessions" value="32"/>
      <param name="sessions-per-second" value="20"/>
      <param name="rtp-start-port" value="36000"/>
      <param name="rtp-end-port" value="36199"/>
    </settings></configuration>
    <configuration name="modules.conf"><modules>
      <load module="mod_logfile"/>
      <load module="mod_commands"/>
      <load module="mod_dialplan_xml"/>
      <load module="mod_dptools"/>
      <load module="mod_event_socket"/>
      <load module="mod_sofia"/>
    </modules></configuration>
    <configuration name="logfile.conf"><profiles><profile name="default">
      <mappings><map name="all" value="console,debug,info,notice,warning,err,crit,alert"/></mappings>
    </profile></profiles></configuration>
    <configuration name="event_socket.conf"><settings>
      <param name="listen-ip" value="127.0.0.1"/>
      <param name="listen-port" value="{event}"/>
      <param name="password" value="{password}"/>
    </settings></configuration>
    <configuration name="sofia.conf"><profiles><profile name="internal">
      <settings>
        <param name="sip-ip" value="127.0.0.1"/>
        <param name="rtp-ip" value="127.0.0.1"/>
        <param name="sip-port" value="{sip}"/>
        <param name="context" value="default"/>
        <param name="dialplan" value="XML"/>
        <param name="rtp-timer-name" value="soft"/>
        <param name="auth-calls" value="false"/>
        <param name="disable-register" value="true"/>
        <param name="inbound-codec-prefs" value="PCMU,PCMA"/>
        <param name="outbound-codec-prefs" value="PCMU,PCMA"/>
        <param name="inbound-late-negotiation" value="false"/>
      </settings>
    </profile></profiles></configuration>
  </section>
  <section name="dialplan"><context name="default">
    {dialplan}
  </context></section>
</document>
"""
(Path(lab) / "conf/freeswitch.xml").write_text(switch)
PY
mkfifo "$lab/console.in"
exec 8<> "$lab/console.in"
"$fs_bin" -nf -c -nonat -np -base "$lab" -conf "$lab/conf" -log "$lab/log" \
  -run "$lab/run" -db "$lab/db" -storage "$lab/storage" -mod "$module_dir" <&8 > "$lab/console.log" 2>&1 &
switch_pid=$!
cleanup() {
  kill "$switch_pid" 2>/dev/null || true
  wait "$switch_pid" 2>/dev/null || true
}
trap cleanup EXIT
printf 'FreeSWITCH logs: %s\n' "$lab"
ready=0
for (( attempt=0; attempt<120; attempt++ )); do
  if "$fs_cli" -H 127.0.0.1 -P "$event_port" -p "$event_password" -x 'sofia status profile internal' \
      > "$lab/profile.txt" 2>/dev/null && grep -q "127.0.0.1:$sip_port" "$lab/profile.txt"; then
    ready=1
    break
  fi
  kill -0 "$switch_pid" || break
  sleep 0.1
done
if (( ready == 0 )); then
  printf 'FreeSWITCH internal profile did not start. See %s/console.log\n' "$lab" >&2
  exit 1
fi
"$fs_cli" -H 127.0.0.1 -P "$event_port" -p "$event_password" -x status > "$lab/status.txt"
SWITCH_SIP_PORT="$sip_port" SWITCH_GATEWAY_PORT="$gateway_port" \
  SWITCH_TRANSCODE_EXTENSION="$transcode_extension" "$root/tests/media/run.sh" "$@"
