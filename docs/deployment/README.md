# Java 中控与 Fish ATD 部署

确认基础语音栈时先走[临时分机回环](../guides/quickstart.md)。第三方语音后端使用[独立 JAR 和显式绑定](../guides/provider.md)。日常启动沿用原有内置模式，首次回环不启动日常程序。

[通话控制](../operations.md)使用本机私有目录和五个精确代理入口。网页拨测开启时可执行[双频媒体自检](../architecture/transport.md#webrtc-自检)。发布时核对控制台脚本、Java 包和路由。保留[网页清单、静态包与回退步骤](../releases/README.md#网站版本与回退)，按摘要核对实际站点，单独保留归档。转人工依赖已配置的直连坐席。

[隔离剧本入口](../playbooks.md)使用现有 Java 控制服务。启动脚本设置 `MJSIP_PLAYBOOK_DIR` 后增加 9988。管理目录须为本机私有绝对路径，与站点和只读发布包分开。仅转人工要求额外启用直连扩展。恢复原程序时保留版本目录。

[网页语音测试](voice-test.md)说明如何发布拨号面板、升级同源 WebSocket，以及如何从实际接听和浏览器渲染回执判断通话状态。

[可选人声检测、受话人和声纹服务](caller-evidence.md)独立启用，基础包不需要原生库和模型文件。

[通话诊断站部署](diagnostics.md)说明 9989 本机追踪、独立历史表、受管合成自检和 8080 诊断读取入口。开关、数据库迁移和站点部署分开管理。

[电话体验策略](experience.md)使用 `@docs/deployment/experience.args`，含动态句末确认、首段合成与静音处理、短问让话和上下文控制。可额外启用独立的本机 0.5B 承接语服务。默认策略不依赖这个进程。

[技术文档](../README.md) · [架构图](../architecture/README.md) · [参数及默认值](configuration.md) · [运行状态与故障边界](../verification/README.md)

**使用 Java 接管控制时，请按[Java 控制模式](java-control.md)部署。** 该入口使用 19300、19372、独立文字组件和 MySQL。未显式指定控制模式时，提供 `MJSIP_ATD_DB_URL` 会选择 Java，没有该变量则保留原部署。两套链路的端口、凭据和评测授权互不借用。

Java 模式先核对[依赖和构建制品](reproduce.md)与[模型环境清单](../../inference/README.md)。只有外置权重和推理适配文件齐全，模型服务才能启动。声音端独立启动默认标准解码，受管体验包可按[安装清单](java-control.md)启用短窗合并计算。`ATD_TURN_POLICY` 默认 `standard`，其余组合和回退见[单独部署](java-control.md)。[故障边界](../architecture/atd-failures.md)区分建呼前拒接和通话内的原通重问。

[可选媒体组件与回退](optional-media.md)包含上行原生库、受控采音和 Live 委派入口。常规 9989 启动无需这些组件。

[本机承接语的等待阈值](experience.md#配置承接语等待时间)只作用于 Java 电话，支持启动参数和受管的逐通配置。核对时把下一通设置与最近一次实际装配分开。

[TEN Q4 句末复核](ten-turn.md) 只供启用了 Fish ATD 的 Java 链路选用。现有追踪站提供[部署指南与系统架构](diagnostics.md#站内指南)，停机也能查阅。

## 统一模型入口

在具备控制扩展的 Java 制品上，可选择[统一模型网关](java-control.md#统一模型入口)。SIP 和 RTP 继续进入 Java，JDBC 仍直接访问专库。只将模型流量经由回环端口分发。独立检测器要求 `atd-detector/1`，旧兼容服务不能以改端口的方式接入。部署方可以用短时有效的接听许可控制单路摘机与排空。

## 兼容模式

以下章节仅对应 `MJSIP_ATD_CONTROL=legacy`，可用于已有的 9300、9372 服务与工作台适配器。

**部署单元是一套 Java 网关、一套本机判轮和语音服务以及一个文字模型连接。** 本页给出受控 Mac 的回环配置。例子单独开放 SIP 9989，既有交换机路由、浏览器准入和人工坐席可按需单独配置。

| 需要的入口 | 依赖和边界 |
|---|---|
| 原有 FreeSWITCH → Java | 按[项目首页](../../README.md)配置 SIP、RTP 与原路由。用 9989 时还需相同的 ATD 与语音服务 |
| 本机 SIP 直连 | 使用下文两组进程，SIP 终端直接拨 Java。无须经过 FreeSWITCH |
| WebRTC 直连与人工切换 | 另需浏览器允许的分机、证书、私钥、主叫与坐席接口。参见[直连配置](../direct-local.md) |
| 双接入与独立业务节点 | 另需独立身份和双向 TLS。参见[独立中继](../direct-relay.md) |

```mermaid
flowchart TB
  sip["SIP 终端"] -->|信令与媒体| gw["Java 网关 · 9989"]
  gw <-->|WS 9300| det["Fish ATD · MLX"]
  gw <-->|WS 9372| speech["语音服务 · ASR 与 TTS"]
  speech <-->|本机适配| adapter["文字连接适配器"]
  adapter <-->|文字请求与增量| model["配置的文字服务"]
  ops["本机管理端"] -->|HTTP 19792| gw
```

**模型约束。** 配套 `local_mac/cascade/launch.py` 会检查服务返回 `model=deepseek-flash` 且 `thinking=false`。外部服务需与该适配器匹配。更换提供方还涉及协议、模型绑定、用量记录和健康检查，仅更换密钥不足以改变协议。语音留在本机，外发内容可能包含识别文字、历史、用户指令及结构化约束。

## 制品和依赖

选择[原生媒体扩展](optional-media.md#实时媒体扩展)时使用 `-Pmedia-engine`，核对随包库摘要、架构和协商结果。仅修改 JVM 参数不会给基础包安装编解码器。受管 `experience` 会在包含扩展库时额外选择自适应接收、扩展编码和均衡声学处理，既有话轮参数仍从 `experience.args` 读取。

使用 JDK 21、配套 Java 工程、Bash、本机 Python 与已安装的 Mac 模型环境。基础构建顺序见[项目首页](../../README.md)。基础工程和带 `atd-cascade` 的扩展实现需要区分。没有配套类时，标准构建不能凭参数开启扩展功能。

- `target/mjsip-media-gateway-0.1.0-SNAPSHOT.jar` 供启动器加载 `AtdEvaluation`。启动器按这个路径查找，单独准备直连 JAR 不够。
- `target/direct/mjsip-media-gateway-direct.jar` 供独立电话进程使用，应包含 `AtdSpeechCall`。浏览器接入另需 `BrowserSip`。常规 Maven 构建不会自动将制品安装到直连目录。
- 检查两个 JAR 是否包含所需类，并将文件摘要与部署清单核对。下列命令只读制品，不启动通话。

```bash
set -eu
source scripts/toolchain.sh
java -version
base=target/mjsip-media-gateway-0.1.0-SNAPSHOT.jar
direct=target/direct/mjsip-media-gateway-direct.jar
test -s "$base"
test -s "$direct"
jar tf "$base" | grep '/provider/atd/AtdEvaluation.class$'
jar tf "$direct" | grep '/provider/atd/AtdSpeechCall.class$'
shasum -a 256 "$base" "$direct"
```

类名只能确认相应入口存在。两个 JAR 即使都有 ATD 类，也可能支持不同的消息或开关。9373 和 9374 适配端就绪，不代表电话 JVM 支持相同策略。需要打断后再答扩展时，以下只读检查覆盖 JVM 属性和合成恢复标志，不会运行网关。请从 Java 工程根目录执行。

```bash
set -eu
python3 - <<'CHECK'
from pathlib import Path
from zipfile import ZipFile

jar = "target/direct/mjsip-media-gateway-direct.jar"
with ZipFile(jar) as package:
    data = package.read("BOOT-INF/classes/com/remond/speechgateway/provider/atd/AtdSpeechCall.class")
keys = ["recover_tts"]
for name in ("p0.args", "reply.args"):
    for opt in (Path("docs/deployment") / name).read_text().splitlines():
        keys.append(opt[2:].split("=")[0])
missing = [key for key in keys if key.encode() not in data]
if missing:
    raise SystemExit("制品缺少参数或能力 " + ", ".join(missing))
print("直连制品包含所列能力标识。开关实际生效还取决于运行配置和握手。")
CHECK
```

## 语音端和端口

在两个独立 Bash 终端使用相同的部署配置。`JAVA_GATEWAY_ROOT` 和 `FISH_ROOT` 使用两个工程根目录的绝对路径。`PRIVATE_RUN_DIR` 为本机专用、仅运行用户可读写的持久目录，使用绝对路径并放在 Git 与站点之外。重启沿用同一本账本。不要把密钥放在命令、文档、日志或 Git 中。

三个运行环境的责任不同。

- `local_mac/.venv/bin/python` 加载 8 位 Fish ATD。`local_mac/vendor/AmphionLive/mac/.venv/bin/python` 提供 Qwen3-ASR、SenseVoice、Kokoro 所需依赖。
- 文字适配器另有运行目录和解释器。`VOICE_HOME` 默认为 `$HOME/.local/share/voice-cascade-runtime`，其 `current/voice/providers/flash.py` 须存在。`VOICE_PYTHON` 默认指向该目录下的 `runtimes/py312-6c88949/bin/python`。调用方也可显式指定 `--workbench` 和 `--workbench-python`。
- `TOTAL_USD`、`CALL_USD` 是下面示例自定义的 Shell 变量，分别传给 `--max-usd` 和 `--per-call`。启动器约束为 `0 < CALL_USD ≤ TOTAL_USD ≤ 1000` 且 `CALL_USD ≤ 10`。未传 `--per-call` 时程序默认 0.05，电话 JVM 的限额默认仍为 0。使用真实文字服务前须明确授权与实际限额。

| 服务 | 本机默认或示例端口 | 核对方式 |
|---|---|---|
| Fish ATD | TCP 9300 | `/health` 返回 `ok`、`tick_ms=320`、`text_bits=8`，空闲时完成十拍检查 |
| 语音服务 | TCP 9372 | `/health` 检查 `ok`、`busy`、`model`、`thinking`、`preconnect` |
| Java 预调用与仅定稿适配器 | TCP 9373、9374 | 验证 `voice-eval/1` 探针及对应 V8 版本，不用 HTTP 检查这两个端口 |
| 本示例 SIP 实例 | HTTP 19792、SIP/UDP 15089、RTP/RTCP UDP 46200–46219 | 只绑定回环，使用前确认未占用。与普通网关端口分开 |

终端 A 先核对路径、类型和端口。只在确认授权使用该文字服务后运行以下命令。启动器会检查模型和适配器端口占用。若要改端口，使用 `--atd-port`、`--speech-port`、`--prefetch-port`、`--final-port`，并让 Java 使用同一对模型端口。

```bash
set -eu
umask 077
: "${JAVA_GATEWAY_ROOT:?需指定 Java 工程}" "${FISH_ROOT:?需指定 Fish 工程}"
: "${PRIVATE_RUN_DIR:?需指定私有账本目录}" "${TOTAL_USD:?需指定已授权总额}" "${CALL_USD:?需指定启动器参数}"
test -d "$PRIVATE_RUN_DIR" && test -w "$PRIVATE_RUN_DIR" || exit 1
test -s "$JAVA_GATEWAY_ROOT/target/mjsip-media-gateway-0.1.0-SNAPSHOT.jar"
cd "$FISH_ROOT/local_mac"
test -x .venv/bin/python
test -x vendor/AmphionLive/mac/.venv/bin/python
./fish-atd-cascade --java-project "$JAVA_GATEWAY_ROOT" \
  --ledger "$PRIVATE_RUN_DIR/flash.jsonl" --max-usd "$TOTAL_USD" --per-call "$CALL_USD" \
  --check-detector --preconnect
```

等四个端点全部就绪。检测器空闲时首拍须在 3.2 秒内返回，末三拍各自落后不超过 320 毫秒。健康接口能访问仍可能有首拍超时。`--preconnect` 还依赖文字客户端支持，应核对 `/health` 中的 `preconnect` 和实际发送前等待。本机默认只有一个模型席位，适配器与电话不能同时占用。

## Java SIP 入口

终端 B 使用与 A 一致的 `CALL_USD`。下例仅对当前子进程增加 `9989` 业务映射，不配置浏览器入口。若无法确认本机已有路由和端口，先核对配置再运行。

```bash
set -eu
cd "${JAVA_GATEWAY_ROOT:?需指定 Java 工程}"
source scripts/toolchain.sh
: "${CALL_USD:?需与终端 A 一致}"
test -s target/direct/mjsip-media-gateway-direct.jar
HTTP_BIND_IP=127.0.0.1 HTTP_PORT=19792 \
SIP_BIND_IP=127.0.0.1 SIP_ADVERTISE_IP=127.0.0.1 SIP_PORT=15089 \
RTP_BIND_IP=127.0.0.1 RTP_ADVERTISE_IP=127.0.0.1 RTP_MIN_PORT=46200 RTP_MAX_PORT=46219 \
SPEECH_MODE=external MJSIP_ATD_CONTROL=legacy MJSIP_SPEECH_LIMIT="$CALL_USD" MJSIP_ATD_PORT=9300 MJSIP_SPEECH_PORT=9372 \
java -jar target/direct/mjsip-media-gateway-direct.jar \
  '--gateway.routing.routes[9989].mode=atd-cascade'
```

本例只启用 SIP 分机，未开启 `gateway.direct.enabled`。因此 `/direct/status`、浏览器入口和直连专属准入限制不生效，仍受通用媒体容量和模型实际席位约束。

### 选择话轮与回答策略

上面的命令使用默认策略。需要其他组合时，替换 `java -jar` 这一段，保留相同的 JAR、路由、模型、音色和环境。JVM 参数文件必须在 `-jar` 前。环境中的额外 Java 选项也可能改变结果。

| 目的 | Java 命令开头 |
|---|---|
| 默认行为 | `java -jar` |
| 提前暂停、识别刷新、句末确认和预连接保留 | `java @docs/deployment/p0.args -jar` |
| 同时启用复查、追问聚焦和首段分割 | `java @docs/deployment/p0.args @docs/deployment/reply.args -jar` |

[四项参数](p0.args)控制提前暂停、刷新、句末确认和预连接保留。[三项参数](reply.args)控制预连接复查、追问聚焦和首段合成。`recheckWarm` 依赖 `retainWarm`、跟进预连接和 Fish 的 `--preconnect`。`replyHead` 依赖 Fish 允许长句分段。关闭快速、低延迟、预调用或跟进开关会影响实际命中。各策略的有效条件见[参数表](configuration.md)。

Java 控制入口还支持[独立的首问、句末、插话和识别排队选项](java-control.md)。这些选项默认关闭，不随 `p0.args` 或 `reply.args` 批量启用。回答证据和隐私检查始终生效。

## 就绪与连通性

另开终端检查以下地址。示例使用上文端口，绕过系统 HTTP 代理。健康检查只确认进程状态，不会主动拨号。

```bash
set -eu
for path in 9300/health 9372/health 19792/healthz 19792/actuator/health 19792/actuator/health/readiness
do
  curl --noproxy 127.0.0.1 --max-time 5 -fsS "http://127.0.0.1:$path"
  printf '\n'
done
curl --noproxy 127.0.0.1 --max-time 5 -fsS http://127.0.0.1:19792/actuator/prometheus -o /dev/null
```

- `/healthz` 返回 HTTP 200，`status=UP`，`components` 内的 `mediaCore`、`udpTransport` 和 `sipUdp` 为 `UP`。另查 `acceptingNewCalls`、`availableMediaSlots` 和模型席位。网关满载时仍可健康。
- 级联后端可用且已允许文字外发与用量时，本机 SIP 地址是 `sip:9989@127.0.0.1:15089`。协商 PCMA 或 PCMU。挂机后通话、媒体位置和语音席位应释放。
- `/health` 中 `draining=true` 表示 ATD 的网络连接已结束、最后一帧仍在处理。`busy=true` 则表示语音服务正在占用。检查依据见[可观测性](../verification/README.md)。

## 恢复默认配置与关闭

| 目的 | 做法 | 保留的行为 |
|---|---|---|
| 关闭回答侧扩展 | 从终端 B 撤掉 `@docs/deployment/reply.args` 并重启该实例 | 仍可保留 `p0.args` 的让话与句末策略 |
| 恢复默认话轮策略 | 同时撤掉两个参数文件，并检查环境中是否另有同名 JVM 选项 | 使用当前制品默认值。默认预调用如需关闭，另设 `MJSIP_ATD_PREFETCH=off` |
| 退出本机直连 | 停止引入呼叫，待现有通话结束。先关闭本实例 B，再用 Ctrl+C 关闭 A | 启动器收回自己创建的进程。累计账本保留，已发生的用量不会撤回 |
| 回退制品 | 选择明确匹配的 Java、语音端和配置组合，核实摘要后恢复 | 参数回退无法还原其他制品的实现。保留原接入路由可降低切换影响 |

常规网关、接入备用进程与语音服务独立管理。不能用全局结束 Java 或 Python 进程的方式关闭某一套实例。
