#!/usr/bin/env bash
set -euo pipefail

root="$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd -P)"
source "$root/scripts/toolchain.sh"
jar="${GATEWAY_JAR:-$root/target/mjsip-media-gateway-0.1.0-SNAPSHOT.jar}"
seconds="${1:-1800}"
shards="${2:-4}"
log_root="${SIP_RTP_LOG_ROOT:-$root/.local/sip-rtp-concurrency}"
mkdir -p "$log_root"
run="$(mktemp -d "$log_root/run.XXXXXXXX")"
runtime="$(mktemp -d "$run/runtime.XXXXXXXX")"
trap 'rm -rf -- "$runtime"' EXIT

(cd "$runtime" && unzip -q "$jar" 'BOOT-INF/lib/*.jar' 'BOOT-INF/classes/*')
cp="$runtime:$runtime/BOOT-INF/classes:$runtime/BOOT-INF/lib/*"
javac -cp "$cp" -d "$runtime" "$root/tests/media/SipRtpConcurrentProbe.java"
shasum -a 256 "$jar" > "$run/artifact.sha256"
cat > "$runtime/logback.xml" <<'XML'
<configuration>
  <appender name="STDOUT" class="ch.qos.logback.core.ConsoleAppender">
    <encoder><pattern>%d{HH:mm:ss.SSS} %level %logger - %msg%n</pattern></encoder>
  </appender>
  <root level="WARN"><appender-ref ref="STDOUT"/></root>
</configuration>
XML

printf 'SIP/RTP evidence: %s\n' "$run"
java -Xms256m -Xmx768m -Dlogback.configurationFile="$runtime/logback.xml" -cp "$cp" \
  com.remond.speechgateway.media.SipRtpConcurrentProbe "$seconds" "$shards" | tee "$run/mixed.log"
