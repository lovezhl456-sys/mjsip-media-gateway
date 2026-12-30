#!/usr/bin/env bash
# Source this file to use the workspace JDK and Maven, or provide both on PATH.
_gateway_scripts="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd -P)"
_gateway_tools="$(cd "$_gateway_scripts/../.." && pwd -P)/.local-tools"
if [[ -d "$_gateway_tools/jdk-21" ]]; then
  export JAVA_HOME="${JAVA_HOME:-$_gateway_tools/jdk-21}"
fi
if [[ -n "${JAVA_HOME:-}" ]]; then
  export PATH="$JAVA_HOME/bin:$PATH"
fi
if [[ -x "$_gateway_tools/apache-maven-3.9.16/bin/mvn" ]]; then
  export PATH="$_gateway_tools/apache-maven-3.9.16/bin:$PATH"
fi
unset _gateway_scripts _gateway_tools

# 构建与启动都先核对实际选择的 Java，避免在旧版本上加载新制品。
if [[ -n "${JAVA_HOME:-}" && ! -x "$JAVA_HOME/bin/java" ]]; then
  echo 'JAVA_HOME 必须指向有效的 JDK 21 根目录' >&2
  return 1
fi
_voice_java_spec="$(java -XshowSettings:properties -version 2>&1 | awk '$1=="java.specification.version" {print $3}' || true)"
if [[ ! "$_voice_java_spec" =~ ^[0-9]+$ ]] || (( _voice_java_spec < 21 )); then
  echo "语音服务需要 JDK 21 或更高版本，当前 Java 为 ${_voice_java_spec:-不可用}。请检查 JAVA_HOME 和 PATH。" >&2
  unset _voice_java_spec
  return 1
fi
unset _voice_java_spec
