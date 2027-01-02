#!/usr/bin/env bash

set -euo pipefail

# 只读导出指定提交，在临时目录中验证补丁和构建。
SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd -P)"
PROJECT_DIR="$(cd "${SCRIPT_DIR}/.." && pwd -P)"
source "${SCRIPT_DIR}/toolchain.sh"
MEDIA_CORE_SOURCE="${MEDIA_CORE_SOURCE:-${PROJECT_DIR}/../media-core}"
MAVEN_REPO_LOCAL="${MAVEN_REPO_LOCAL:-${PROJECT_DIR}/.m2/repository}"
MEDIA_PARENT_GIT_URL="${MEDIA_PARENT_GIT_URL:-https://github.com/RestComm/media-parent.git}"
MEDIA_CORE_COMMIT="07b8703343708599f60af66bae62aded77ee81b5"
MEDIA_PARENT_TAG="8.0.0-32"
MEDIA_PARENT_COMMIT_PREFIX="00e0569"
# 同一文件会被多个补丁依次修改，顺序属于构建契约。
PATCHES=(
  jdk-compat
  splitter-quiescence
  rfc2833-event-identity
  rtp-transmit-callback
  rtp-timing
  rtp-playout-clock
  rtcp-sdes-boundaries
  scheduler-lifecycle
  udp-selector-balance
  udp-readiness
  udp-channel-close
  udp-port-search
  rtp-playback-generation
  rtp-pacing
  transient-icmp
  media-deadline
  rtcp-member-snapshot
  rtcp-report-delivery
  udp-receive-lifecycle
  rtp-g711-overflow
  rtp-idle-recovery
  g711-endpoints
  audio-engine
  wideband
  udp-batch
)
WORK_ROOT=""
SOURCE_STATUS_BEFORE=""

die() {
  printf '错误：%s\n' "$*" >&2
  exit 1
}

need_command() {
  command -v "$1" >/dev/null 2>&1 || die "缺少命令 $1"
}

cleanup() {
  local exit_code=$?
  if [[ -n "${WORK_ROOT}" && -d "${WORK_ROOT}" ]]; then
    if [[ "${KEEP_WORK_DIR:-0}" == "1" ]]; then
      printf '保留临时工作目录：%s\n' "${WORK_ROOT}" >&2
    else
      case "${WORK_ROOT}" in
        "${TMPDIR:-/tmp}"/speech-gateway-java.*|/tmp/speech-gateway-java.*|/private/tmp/speech-gateway-java.*)
          rm -rf -- "${WORK_ROOT}"
          ;;
        *)
          printf '拒绝删除未识别的临时路径：%s\n' "${WORK_ROOT}" >&2
          ;;
      esac
    fi
  fi

  if [[ -d "${MEDIA_CORE_SOURCE}/.git" ]]; then
    local source_status_after
    source_status_after="$(git --no-optional-locks -C "${MEDIA_CORE_SOURCE}" status --porcelain --untracked-files=all)"
    if [[ "${source_status_after}" != "${SOURCE_STATUS_BEFORE}" ]]; then
      printf '错误：源 Media Core 工作树在运行期间发生了变化，请人工检查 %s\n' "${MEDIA_CORE_SOURCE}" >&2
      exit_code=1
    fi
  fi
  exit "${exit_code}"
}

case "${1:-}" in
  "") check_only=0 ;;
  --check-patches) check_only=1 ;;
  *) die "用法 scripts/bootstrap-media-core.sh [--check-patches]" ;;
esac
[[ $# -le 1 ]] || die "参数过多"
need_command git
need_command tar
need_command java
need_command mvn
need_command mktemp

java_version="$(java -version 2>&1 | awk -F '"' 'NR == 1 {print $2}')"
java_major="${java_version%%.*}"
if [[ "${java_major}" == "1" ]]; then
  java_major="$(printf '%s' "${java_version}" | cut -d. -f2)"
fi
[[ "${java_major}" == "21" ]] || die "需要 JDK 21，当前 java -version 为 ${java_version:-未知}"

maven_version="$(mvn -version 2>/dev/null | awk 'NR == 1 {print $3}')"
[[ -n "${maven_version}" ]] || die "无法读取 Maven 版本"

[[ -d "${MEDIA_CORE_SOURCE}/.git" ]] || die "未找到 Media Core Git 仓库：${MEDIA_CORE_SOURCE}"
for patch in "${PATCHES[@]}"; do
  [[ -s "${PROJECT_DIR}/patches/media-core-${patch}.patch" ]] || die "缺少补丁 media-core-${patch}.patch"
done
source_commit="$(git -C "${MEDIA_CORE_SOURCE}" rev-parse HEAD)"
[[ "${source_commit}" == "${MEDIA_CORE_COMMIT}" ]] || die "Media Core 基线不匹配：期望 ${MEDIA_CORE_COMMIT}，实际 ${source_commit}"

source_origin="$(git -C "${MEDIA_CORE_SOURCE}" remote get-url origin 2>/dev/null || true)"
case "${source_origin}" in
  https://github.com/RestComm/media-core|https://github.com/RestComm/media-core.git|git@github.com:RestComm/media-core.git)
    ;;
  *)
    die "Media Core origin 不是预期的 RestComm 官方仓库"
    ;;
esac

SOURCE_STATUS_BEFORE="$(git --no-optional-locks -C "${MEDIA_CORE_SOURCE}" status --porcelain --untracked-files=all)"
[[ -z "${SOURCE_STATUS_BEFORE}" ]] || die "Media Core 源工作树不干净，为避免忽略未提交内容已停止"

WORK_ROOT="$(mktemp -d "${TMPDIR:-/tmp}/speech-gateway-java.XXXXXX")"
trap cleanup EXIT

printf '工具检查通过：Java %s，Maven %s\n' "${java_version}" "${maven_version}"
printf '临时工作目录：%s\n' "${WORK_ROOT}"

mkdir "${WORK_ROOT}/media-core"
git -C "${MEDIA_CORE_SOURCE}" archive --format=tar "${MEDIA_CORE_COMMIT}" | tar -xf - -C "${WORK_ROOT}/media-core"
for patch in "${PATCHES[@]}"; do
  GIT_CEILING_DIRECTORIES="${WORK_ROOT}" git -C "${WORK_ROOT}/media-core" apply --no-index \
    "${PROJECT_DIR}/patches/media-core-${patch}.patch" || die "无法应用补丁 media-core-${patch}.patch"
done
printf 'Media Core %s 的 %d 项补丁已全部应用。\n' "${MEDIA_CORE_COMMIT}" "${#PATCHES[@]}"
if [[ "$check_only" == 1 ]]; then
  exit 0
fi

mkdir -p "${MAVEN_REPO_LOCAL}"
MAVEN_REPO_LOCAL="$(cd "${MAVEN_REPO_LOCAL}" && pwd -P)"
printf '本地 Maven 仓库：%s\n' "${MAVEN_REPO_LOCAL}"
parent_pom="${MAVEN_REPO_LOCAL}/org/restcomm/media/media-parent/${MEDIA_PARENT_TAG}/media-parent-${MEDIA_PARENT_TAG}.pom"
if [[ -f "${parent_pom}" && "${FORCE_REBUILD:-0}" != "1" ]]; then
  printf 'Media Parent %s 已存在，跳过安装。\n' "${MEDIA_PARENT_TAG}"
else
  printf '将联网从官方仓库获取 Media Parent tag %s。\n' "${MEDIA_PARENT_TAG}"
  git clone --quiet --branch "${MEDIA_PARENT_TAG}" --depth 1 "${MEDIA_PARENT_GIT_URL}" "${WORK_ROOT}/media-parent"
  parent_commit="$(git -C "${WORK_ROOT}/media-parent" rev-parse HEAD)"
  [[ "${parent_commit}" == "${MEDIA_PARENT_COMMIT_PREFIX}"* ]] || die "Media Parent tag 指向意外提交：${parent_commit}"
  mvn -f "${WORK_ROOT}/media-parent/pom.xml" \
    -Dmaven.repo.local="${MAVEN_REPO_LOCAL}" \
    -DskipTests -Dmaven.test.skip=true install
fi

# 显式选中根 POM 与 RTP+G.711 所需的 13 个模块；不构建旧 pcap 模块。
MEDIA_CORE_PROJECTS='.,concurrent,scheduler,spi,component,codec,codec/g711,network,sdp,stun,ice,resource,resource/dtmf,rtp'
mvn -f "${WORK_ROOT}/media-core/pom.xml" \
  -Dmaven.repo.local="${MAVEN_REPO_LOCAL}" \
  -DskipTests -Dmaven.test.skip=true \
  -pl "${MEDIA_CORE_PROJECTS}" -am install

for artifact in \
  "org/restcomm/media/media-core/8.2.0-SNAPSHOT/media-core-8.2.0-SNAPSHOT.pom" \
  "org/restcomm/media/core/media-core-rtp/8.2.0-SNAPSHOT/media-core-rtp-8.2.0-SNAPSHOT.jar" \
  "org/restcomm/media/core/codec/media-core-codec-g711/8.2.0-SNAPSHOT/media-core-codec-g711-8.2.0-SNAPSHOT.jar"
do
  [[ -f "${MAVEN_REPO_LOCAL}/${artifact}" ]] || die "构建后缺少产物：${artifact}"
done

[[ -z "$(git --no-optional-locks -C "${MEDIA_CORE_SOURCE}" status --porcelain --untracked-files=all)" ]] || die "Media Core 源工作树意外发生变化"
printf '\nMedia Core RTP + G.711 依赖已安装，原仓库保持不变。\n'
printf '下一步：MAVEN_REPO_LOCAL="%s" ./scripts/mvnw verify\n' "${MAVEN_REPO_LOCAL}"
