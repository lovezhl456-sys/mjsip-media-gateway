#!/usr/bin/env bash
set -euo pipefail

project="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd -P)"
source "$project/scripts/toolchain.sh"
maven_repository="${MAVEN_REPO_LOCAL:-$project/.m2/repository}"
mkdir -p "$maven_repository"
maven_repository="$(cd "$maven_repository" && pwd -P)"
revision=1d69f38e00b486411108700dcc96716fd4ff35ca
work="$(mktemp -d "${TMPDIR:-/tmp}/gateway-mjsip.XXXXXXXX")"
cleanup() {
  rm -rf -- "$work"
}
trap cleanup EXIT

git -C "$work" init --quiet
git -C "$work" fetch --quiet --depth 1 https://github.com/haumacher/mjSIP.git "$revision"
git -C "$work" checkout --quiet --detach FETCH_HEAD
[[ "$(git -C "$work" rev-parse HEAD)" == "$revision" ]]
mvn -B -ntp -f "$work/pom.xml" -pl mjsip-sip -am \
  -Dmaven.repo.local="$maven_repository" -Dgpg.skip=true -Dgpg.skip=true -DskipTests install
