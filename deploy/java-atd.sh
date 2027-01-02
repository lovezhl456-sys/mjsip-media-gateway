#!/usr/bin/env bash
# 单独启动 9989 的 Java 控制入口。模型、MySQL 各自部署，不向 Python 导出运行凭据。
set +x
set -euo pipefail
umask 077
root="$(cd -P "$(dirname "${BASH_SOURCE[0]}")/.." && pwd -P)"
cd "$root"
source scripts/toolchain.sh
[[ $# == 0 ]] || { echo '部署参数通过环境设置，不接受命令行凭据。' >&2; exit 2; }
: "${MJSIP_ATD_DB_URL:?缺少独立的 MySQL 连接配置}"
: "${MJSIP_ATD_DB_USER:?缺少数据库账号}"
: "${MJSIP_ATD_DB_PASSWORD:?缺少数据库口令}"
: "${MJSIP_ATD_DB_PROFILE:?缺少模型配置名}"
if [[ "${MJSIP_SPEECH_LIMIT:-0}" != 0 ]]; then
    echo '请先核对 MySQL 单通上限并移除旧的 MJSIP_SPEECH_LIMIT。' >&2
    exit 2
fi
jar_path="${ATD_GATEWAY_JAR:-target/direct/mjsip-media-gateway-direct.jar}"
[[ -r "$jar_path" ]] || { echo '缺少 Java 中控制品，请参阅 docs/deployment/java-control.md。' >&2; exit 1; }
entries="$(jar tf "$jar_path")"
[[ "$entries" == *"/atd/control/JavaSpeechController.class"* && "$entries" == *"BOOT-INF/lib/voice-llm-"* && "$entries" == *"BOOT-INF/lib/voice-test-ws-"* && "$entries" == *"BOOT-INF/lib/mysql-connector-j-"* ]] || {
    echo '指定制品缺少 Java 控制入口、文字模型、网页拨测组件或 MySQL 驱动。' >&2
    exit 1
}
export MJSIP_ATD_CONTROL=java SPEECH_MODE=external
export HTTP_BIND_IP=127.0.0.1 HTTP_PORT="${HTTP_PORT:-19792}"
export SIP_BIND_IP=127.0.0.1 SIP_ADVERTISE_IP=127.0.0.1 SIP_PORT="${SIP_PORT:-15089}"
export RTP_BIND_IP=127.0.0.1 RTP_ADVERTISE_IP=127.0.0.1
export RTP_MIN_PORT="${RTP_MIN_PORT:-46200}" RTP_MAX_PORT="${RTP_MAX_PORT:-46219}"
export MJSIP_ATD_PORT="${MJSIP_ATD_PORT:-19300}" MJSIP_SPEECH_PORT="${MJSIP_SPEECH_PORT:-19372}"
args=()
case "${ATD_TURN_POLICY:-standard}" in
    standard) ;;
    p0) args=(@docs/deployment/p0.args) ;;
    followup) args=(@docs/deployment/p0.args @docs/deployment/reply.args) ;;
    compact) args=(@docs/deployment/p0.args @docs/deployment/reply.args -Dmjsip.atd.compactAnswer=true) ;;
    experience)
        [[ "$entries" == *"/atd/ack/WaitingCue.class"* && "$entries" == *"/atd/policy/ConversationFocus.class"* ]] || {
            echo '当前制品没有本策略需要的语音和上下文组件。' >&2; exit 1;
        }
        args=(@docs/deployment/experience.args)
        # 媒体策略和既有 ATD 参数独立。带原生包的受管版本默认启用三项，普通包沿用基础电话。
        if [[ "$entries" == *"/native-media/libmjsip_media."* ]]; then
            args+=(-Dmjsip.media.adaptive=true -Dmjsip.media.codecs=true -Dmjsip.media.frontend=balanced)
        fi
        if [[ -n "${MJSIP_ATD_ACK_DIR:-}" ]]; then args+=(-Dmjsip.atd.localAck=true); fi
        ;;
    *) echo 'ATD_TURN_POLICY 只能取 standard、p0、followup、compact 或 experience。' >&2; exit 2 ;;
esac
# 只在显式部署时挂入本机推理，不改变已有策略的默认依赖。
if [[ -n "${MJSIP_ATD_VAD_LIBRARY:-}" ]]; then
    [[ "$MJSIP_ATD_VAD_LIBRARY" = /* ]] || { echo 'VAD 库必须使用绝对路径' >&2; exit 2; }
    args+=("-Dmjsip.atd.vadLibrary=$MJSIP_ATD_VAD_LIBRARY")
fi
if [[ "${MJSIP_ATD_ADDRESSEE:-off}" == on ]]; then args+=(-Dmjsip.atd.addressee=true); fi
if [[ -n "${MJSIP_ATD_SPEAKER_PORT:-}" ]]; then
    args+=("-Dmjsip.atd.speakerPort=$MJSIP_ATD_SPEAKER_PORT")
fi
# 仅日常电话默认允许本机拨测。隔离评测或纯 JAR 启动不额外开放接入。
voice_test="${MJSIP_ATD_VOICE_TEST:-}"
if [[ -z "$voice_test" ]]; then
    voice_test=false
    if [[ "$MJSIP_ATD_DB_PROFILE" == mjsip_daily_gpt && -z "${MJSIP_ATD_TEST_PIN:-}${MJSIP_ATD_PROBE_CHANNEL:-}" ]]; then
        voice_test=true
    fi
fi
[[ "$voice_test" == true || "$voice_test" == false ]] || { echo 'MJSIP_ATD_VOICE_TEST 只能取 true 或 false' >&2; exit 2; }
routes=('--gateway.routing.routes[9989].mode=atd-cascade')
if [[ -n "${MJSIP_PLAYBOOK_DIR:-}" ]]; then
    [[ "$MJSIP_PLAYBOOK_DIR" = /* ]] || { echo '剧本目录必须是绝对路径' >&2; exit 2; }
    routes+=('--gateway.routing.routes[9988].mode=atd-cascade' '--gateway.routing.routes[9988].playbook=true'
        "--gateway.operations.directory=$MJSIP_PLAYBOOK_DIR/operations"
        "--gateway.playbooks.directory=$MJSIP_PLAYBOOK_DIR" '--gateway.playbooks.seed-number=9988')
    if [[ -n "${MJSIP_PLAYBOOK_FILE:-}" ]]; then routes+=("--gateway.playbooks.seed-file=$MJSIP_PLAYBOOK_FILE"); fi
fi
exec java ${args[@]+"${args[@]}"} -jar "$jar_path" "${routes[@]}" "--gateway.voice-test.enabled=$voice_test"
