# 语音中控 · MjSIP Media Gateway

**把 SIP 来电接到语音 AI，用 Java 控制何时回答、何时让话。** 这个 Java 21 / Spring Boot 网关支持 SIP 软电话直连、浏览器语音测试和 FreeSWITCH 转接。

用户说“我想改到周五……下午三点”时，中控可以先准备回答，听到补充内容后撤回旧稿。播报中听到“等一下”时，可以先暂停，确认用户要改口后再清掉旧回答。

[整体架构](#整体架构) · [多路并行调用链](#多路并行调用链) · [核心功能](#核心功能) · [部署方式](#部署方式) · [交互预览](#交互预览) · [下载版本](https://github.com/lovezhl456-sys/mjsip-media-gateway/releases/latest)

**第一次接通**　准备 JDK 21、Maven 3.9、Python 3.12、Git、Bash 和 tar。在独立检出目录运行 `PYTHON=python3.12 ./scripts/first-call`，自动准备公开依赖、验证基础程序并接通临时 9901。已有匹配 JAR 时只需 `./scripts/quickstart`。回环端自动识别两段测试音，脚本完成后释放通话。无需模型账号或日常电话。

[快速上手与排错](docs/guides/quickstart.md) · [接入语音后端](docs/guides/provider.md) · [HTTP 与 WebSocket 接口](docs/reference/api.md) · [行为合同](CONTRACT.md) · [质量检查](docs/verification/quality.md) · [版本与贡献者](CHANGELOG.md)

## 整体架构

下图以 **SIP 电话拨打 9989** 为例。MjSIP 处理接听和挂断，RestComm Media Core 收发音频。模型返回识别稿、判断或声音，Java 决定哪个回答可以播、何时停止，以及哪些已发分句进入下一轮对话。

![整体架构。SIP 终端或 FreeSWITCH 接入 Java 中控，中控调用本机语音服务和文字模型，独立读写 MySQL 并向控制台提供诊断事件。](docs/architecture/gateway-overview.svg)

- **浏览器拨测**走独立的 `voice-test.v1` 接口。一条 WebSocket 用文本帧传 SIP、二进制帧传完整 RTP 包。接通后与原生 SIP 共用接听席位、话轮控制和诊断，无需 FreeSWITCH。
- **电话侧**可接收 10、20、30 或 40 ms 的 G.711 包，内部处理与下行均为 20 ms。上行收音与下行播放并行。
- **模型侧**在本机执行语音识别、判轮和合成。此路径调用外部文字模型时，只提供所需文字与上下文。端到端实时语音模式有独立的数据路径。
- **回执侧**区分“已生成”“已发出”和“对端听到了”。完整发出的分句才进入助手历史，接听端的实际听感还要用接收侧证据确认。

[架构详解](docs/architecture/README.md) · [Java 组件与替换边界](docs/architecture/java-control.md) · [信令与媒体协议](CONTRACT.md)

## 多路并行调用链

**中控收到一路结果就复核一次，无需等齐所有模型。** 主语音识别（ASR）听完整问题，短段 ASR 尽早识别“停一下”或“我说错了”。Fish ATD 通过声音判断用户是接近句末、继续说话，还是准备插话。图中绿色虚线表示选配路径。

![并行调用链。主 ASR、短段 ASR 和 Fish ATD 各自返回 Java。WebRTC VAD 标注起停，TEN 复核中间稿，CAM++ 为受话人判断提供声纹线索。](docs/architecture/parallel-turns.svg)

| 要做的决定 | 依据 | 中控如何处理 |
| --- | --- | --- |
| 用户说完了吗？ | 主识别稿的末音覆盖、Fish ATD 的声学事件、近端是否又起声 | 允许先起草。续说时修订同一问题，旧稿和未获准的音频失效。 |
| 要不要马上停播？ | 短段 ASR、持续近端发声、近期判轮结果和当前播放进度 | 证据不足时可暂缓投递，保留队列。确认打断后取消旧生成，丢弃迟到的旧音频。 |
| 是在跟 AI 说话吗？ | 短稿、原问题、已播内容及可用的 CAM++ 同通声纹 | 识别附和与现场旁话。声纹不确定时保留未知状态，不能据此拒绝客户或验证身份。 |

主 ASR 和语音合成（TTS）共用设备队列，短段 ASR 有独立 CPU 线程。Java 按通话逐条核对回调，丢弃过期稿件和已撤销回答的音频。

WebRTC VAD 标记起声和停声。TEN Q4 默认关闭，在 `guard` 模式下只有及时返回、仍匹配当前稿件的 `unfinished` 才会触发一次额外等待，最多 320 ms。

[判轮与转写](docs/architecture/turns.md) · [打断与恢复](docs/architecture/playback.md) · [VAD、CAM++ 与受话人](docs/deployment/caller-evidence.md) · [TEN Q4](docs/deployment/ten-turn.md)

## 核心功能

| 能力 | 可以做什么 | 接入与实现 |
| --- | --- | --- |
| 电话接入 | 从 SIP 终端或 FreeSWITCH 接听来电，协商 PCMA / PCMU，接收 DTMF 按键 | [拨号计划示例](examples/freeswitch/dialplan-speech-gateway.xml) |
| 媒体处理 | 逐腿自适应抖动缓冲、丢包补偿、来电人声检测及回声处理，可选 Opus、G.722 与 G.729 | [播放与时钟](docs/architecture/playback.md) · [原生媒体构建](docs/deployment/optional-media.md) |
| 通话控制 | 播放、暂停、静音、收号、转接和桥接。按通话腿核对信令、媒体状态与失败后的恢复结果 | [操作与故障定位](docs/operations.md) · [协议](CONTRACT.md) |
| 网页通话 | 在语音中控打开「语音测试」，拨 9989 进行对话。启用剧本后也可拨 9988，使用语音或按键操作 | [网页拨测与协议](docs/deployment/voice-test.md) |
| 业务剧本 | 用 9988 模拟查单、改约核对与转人工。编辑后可先模拟，再按分机发布或回退。已接通的电话保留原版本 | [剧本工作台](docs/playbooks.md) |
| 语音与业务接入 | 由应用直接收发 PCM，接已有 ASR / TTS 和业务接口，或走双向实时语音模型 | [媒体与业务接口](CONTRACT.md) |
| 多轮对话 | 区分续说、附和、改口和叫停，结合已播内容处理下一问 | [上下文与回答](docs/architecture/replies.md) |
| 降低首声等待 | 按策略预连接、提前起草、预合成首段，在正文迟到时单独准备承接语 | [体验策略](docs/deployment/experience.md) |
| 通话诊断 | 按轮次查看识别、判轮、模型、合成与发送时间，定位慢回答和误打断 | [诊断控制台](docs/deployment/diagnostics.md) · [Voice Trace SDK](https://github.com/lovezhl456-sys/voice-trace-sdk) |
| 故障处理与计量 | 双路模式下 Fish 退出后可继续独立识别。外部文字请求预占预算，按回执清算 | [故障与释放](docs/architecture/atd-failures.md) · [用量账本](deploy/mysql/README.md) |

## 部署方式

| 你的目标 | 运行条件 | 建议从这里开始 |
| --- | --- | --- |
| 先看架构和调用时序 | Python 3 和桌面浏览器 | [交互预览](#交互预览)，无需启动电话服务 |
| 验证 SIP 和双向音频 | JDK 21、Maven 3.9、Python 3，无需云端密钥 | [构建与启动](#构建与启动)，运行合成回环 |
| 接自己的语音应用 | 基础网关 + WebSocket 客户端，或配置级联与实时模型 | [基础网关](#基础网关) · [接口协议](CONTRACT.md) |
| 跑图中的 9989 对话 | Java 中控、MySQL 8.4、本机推理环境与模型权重、文字模型出口 | [完整语音对话](#完整语音对话) |
| 从浏览器试拨 | 同源控制台、回环代理、启用网页拨测的 Java 中控和麦克风权限 | [配置 9989 拨测](docs/deployment/voice-test.md) · [启用 9988 模拟业务](docs/playbooks.md) |
| 接已有电话系统 | 已运行的网关和 FreeSWITCH 测试分机 | [拨号计划](examples/freeswitch/dialplan-speech-gateway.xml) · [接入速查](#接入与运维速查) |

### 交互预览

在空目录克隆源码。只想看界面时，启动下面的本机静态服务即可。

```bash
git clone https://github.com/lovezhl456-sys/mjsip-media-gateway.git
cd mjsip-media-gateway
python3 -m http.server 8765 --bind 127.0.0.1 --directory console
```

打开 [系统架构](http://127.0.0.1:8765/#architecture) 或 [部署指南](http://127.0.0.1:8765/#deployment)。试试[短段识别与主动打断](http://127.0.0.1:8765/#architecture/parallel/short?scene=interrupt)，点击组件查看输入、失效条件和源码。预览仅覆盖静态指南，实时状态和通话历史需要[单独部署诊断服务](docs/deployment/diagnostics.md)。按 `Ctrl+C` 结束预览。

## 构建与启动

若跳过预览，请先执行上面的 `git clone` 和 `cd` 两行。以下命令在 `mjsip-media-gateway` 根目录执行。使用 Bash、Git、tar、JDK 21 和 Maven 3.9。首次构建需要联网下载依赖。请使用独立的源码目录，`clean` 会删除该目录下的构建产物。

```bash
git clone --branch v0.1.2 --depth 1 https://github.com/lovezhl456-sys/voice-trace-sdk.git ../voice-trace-sdk
git clone https://github.com/RestComm/media-core.git ../media-core
git -C ../media-core checkout --detach 07b8703343708599f60af66bae62aded77ee81b5

source scripts/toolchain.sh
export MAVEN_REPO_LOCAL="$PWD/.m2/repository"
export MEDIA_CORE_SOURCE="$PWD/../media-core"
./scripts/bootstrap-mjsip.sh
./scripts/bootstrap-media-core.sh
bash ../voice-trace-sdk/build.sh "$MAVEN_REPO_LOCAL"
./scripts/mvnw clean verify
```

生成的 JAR 位于 `target/mjsip-media-gateway-0.1.0-SNAPSHOT.jar`。脚本在临时目录为固定版本的 Media Core 应用补丁。即使关闭运行时追踪，编译仍需 Voice Trace SDK。已有依赖时见[离线构建与制品核验](docs/deployment/reproduce.md)。

**验证电话链路。** 保持在同一终端，执行 `bash tests/media/run.sh`。脚本在备用端口启动网关和模拟语音服务，发起 SIP 呼叫、交换真实 RTP 包并检查下行和挂断回收。出现 `PASS` 且脚本正常退出，表示相应回环场景通过。测试使用合成音频，不需要 FreeSWITCH 或真实模型。

### 基础网关

在同一终端启动 Java 进程。

```bash
java -jar target/mjsip-media-gateway-0.1.0-SNAPSHOT.jar
```

另开终端执行 `curl -fsS http://127.0.0.1:8088/healthz`。默认 SIP 监听 `127.0.0.1:5070`，RTP/RTCP 使用 `40000–40199`。默认 `SPEECH_MODE=external` 由你的应用通过 [WebSocket](CONTRACT.md) 收发音频。单独启动这个 JAR 不会自动接通 AI 对话。

### 完整语音对话

以下是 **Java 控制的 9989 独立部署**。当前仓库的本机推理脚本面向 Apple Silicon 和 Metal。请先核对 [Fish 工程、Python 环境和权重清单](inference/README.md)。仓库不包含外部 Fish 工程、模型权重、已配置的数据库或模型凭据。

1. 依照 [MySQL 专库说明](deploy/mysql/README.md) 和 [Java 控制部署](docs/deployment/java-control.md) 准备模型配置、预算与文字出口。数据库和模型凭据仅在需要它们的进程中注入。
2. 在两个推理终端分别导出环境变量 `FISH_ROOT`，指向含 `local_mac` 和 `realtime` 的 Fish 工程。在仓库根目录分别启动判轮和声音服务。

```bash
# 终端 A · Fish ATD
bash inference/detector.sh --port 19300 --bits 8
```

```bash
# 终端 B · 主识别、短段识别和语音合成
bash inference/serve.sh --port 19372
```

3. 在 Java 终端加载配置好的数据库连接与模型凭据。此例使用 `experience` 体验策略和 `dual` 双路判轮。

```bash
export ATD_GATEWAY_JAR="$PWD/target/mjsip-media-gateway-0.1.0-SNAPSHOT.jar"
export ATD_TURN_POLICY=experience
export MJSIP_ATD_TURN_MODE=dual
bash deploy/java-atd.sh
```

4. 分别检查判轮、声音服务与中控。文字请求可能产生费用。用本机 SIP 客户端拨打 `sip:9989@127.0.0.1:15089`。听到回答后尝试打断，再挂断并检查 `/v1/sessions` 是否清空。

```bash
curl -fsS http://127.0.0.1:19300/health
curl -fsS http://127.0.0.1:19372/health
curl -fsS http://127.0.0.1:19792/healthz
curl -fsS http://127.0.0.1:19792/v1/sessions
```

启动脚本将 `9989` 单独路由到 `atd-cascade`，保持全局 `SPEECH_MODE=external`。该入口默认使用 `46200–46219` 收发 RTP/RTCP。VAD、声纹、受话人、TEN 和本机承接语分别配置。健康检查说明进程就绪，整通对话还要按[电话验证指南](docs/verification/README.md)核对。

## 公开发行版

[版本记录](https://github.com/lovezhl456-sys/mjsip-media-gateway/releases) · [文档目录](docs/README.md) · [部署与配置](docs/deployment/README.md) · [ATD 接口协议](docs/atd-cascade.md) · [贡献与反馈](CONTRIBUTING.md)

按 Git 标签复现发布版本。Maven 的 `0.1.0-SNAPSHOT` 为内部构建版本。需要浏览器 WebRTC 和 SIP 共用媒体资源时，参见默认关闭的[本机双入口与呼叫控制实验](docs/direct-local.md)。

## 接入与运维速查

<details>
<summary>语音接入模式、业务接口与模型配置</summary>

## 语音接入

| SPEECH_MODE | 数据路径 | 配置 |
|---|---|---|
| `external`（默认） | 客户端连接网关 WebSocket，接收电话 PCM 和 DTMF，发送答复音频及打断事件 | [媒体协议](CONTRACT.md) |
| `cascade` | 本地能量与静音检测切分电话音频，经 HTTP ASR 转为文本，再经 HTTP TTS 变为音频 | `SPEECH_API_BASE`、`SPEECH_API_KEY`、`ASR_MODEL`、`TTS_MODEL`、`SPEECH_VOICE` |
| `realtime` | 每通电话建立独立 Realtime WebSocket，以 24 kHz PCM 双向流式交互 | `SPEECH_REALTIME_URL`、`SPEECH_API_KEY`、`REALTIME_MODEL`、`SPEECH_VOICE`、`SPEECH_INSTRUCTIONS` |
| `moss-realtime` | MOSS Live 双工语音，每通电话一个独立 WebSocket，按 RTP 进度回执 | `MOSS_API_KEY`、[配置和协议](CONTRACT.md#moss-live) |
| `moss-interpret` | 单人电话同传，每通可选输入和译出语言，回送译音与双语字幕 | `MOSS_API_KEY`、[同传协议](CONTRACT.md#moss-电话同传) |
| `openai-live` | 每通电话建立独立 GPT-Live-1 WebSocket，用 24 kHz PCM 进行中文订单测试，并委托 GPT-6 Luna 处理请求 | `OPENAI_API_KEY`、[Live WebSocket](https://developers.openai.com/api/docs/guides/voice-websockets?api=live) |
| `openai-live-client` | GPT-Live-1 持续接听并委派给网关内 Agent，Luna 生成文本、阿里标准 TTS 播报 | `OPENAI_API_KEY`、`ALIYUN_NLS_APP_KEY`、`ALIYUN_AK_ID`、`ALIYUN_AK_SECRET` |
| `streaming-cascade` | 腾讯 ASR 持续收音，完成一句后通知业务。网关将业务文本逐句送阿里普通语音合成，收到音频即可播放 | [业务接口与运行限制](CONTRACT.md#腾讯-asr--阿里-tts) |
| `order-lookup` | 模拟订单查询。接通后播报说明，接受电话侧 DTMF 或腾讯 ASR 识别的订单号，使用阿里 TTS 播报结果 | 腾讯 ASR 和阿里 TTS 配置，[订单查询协议](CONTRACT.md#模拟订单查询) |

级联模式默认朗读识别文本，便于验证 ASR 到 TTS 全链。设置 `SPEECH_REPLY_URL` 后，服务向该业务适配器 POST `{"text":"识别内容"}`，取回 `{"text":"回复内容"}` 合成。应用通过会话 WebSocket 收到 `transcript` 事件。Realtime 直接处理语音，配置为检测用户起声时更新播放 generation 并取消当前模型响应。服务按 generation 丢弃旧音频，已经发到对端 RTP 的内容受对端播放缓冲影响。[ASR API](https://developers.openai.com/api/docs/guides/speech-to-text) · [TTS API](https://developers.openai.com/api/docs/guides/text-to-speech) · [Realtime WebSocket](https://developers.openai.com/api/docs/guides/realtime-websocket)

级联服务返回 HTTP 响应头后，网关最多再等待 35 秒读取正文。TTS 仍边读边播，正文超时会结束当前轮，来电可以继续讲话。

使用环境变量配置，示例见 [.env.example](.env.example)。`SPEECH_API_KEY` 可从 `OPENAI_API_KEY` 读取，私有或测试服务可将其留空。

`streaming-cascade` 需开通腾讯实时语音识别和阿里智能语音交互的普通语音合成，并提供实现 JSON-RPC 与 NDJSON 接口的业务服务。按 `.env.example` 向进程注入配置。境内腾讯默认端点使用 `8k_zh`。阿里默认使用北京公网端点和 `xiaoyun` 的 8 kHz PCM。Token 从上海签发，首次合成前获取，距过期 120 秒内按需刷新。

`streaming-cascade` 和 `order-lookup` 每条路由分别限制 ASR 建连和 TTS 建连，各有 16 个执行线程及 64 个等待名额。ASR 关闭和 TTS Token 刷新各用独立执行器，挂断或取消后移除排队中的建连任务。SDK 执行及排队数量通过 `speech.gateway.streaming.sdk.active`、`speech.gateway.streaming.sdk.queued` 按路由和阶段观察。

腾讯实时识别使用官方 `tencentcloud-speech-sdk-java` 1.0.70，阿里普通语音合成使用官方 `nls-sdk-tts` 2.2.19 的 `SpeechSynthesizer`，Token 由阿里 OpenAPI Java SDK 4.7.8 申请。两套语音 SDK 负责协议和任务回调，网关通过 SDK 连接接口提供校验证书的 Java TLS 传输。自定义 `ALIYUN_NLS_TOKEN_URL` 时填写签发服务的根地址。 [腾讯 Java SDK](https://github.com/TencentCloud/tencentcloud-speech-sdk-java) · [阿里普通语音合成 Java SDK](https://help.aliyun.com/zh/isi/user-guide/sdk-for-java-9) · [阿里 Token SDK](https://help.aliyun.com/zh/isi/user-guide/obtain-an-access-token)

`openai-live-client` 默认等待单句合成完成最多 12000 毫秒，可用 `ALIYUN_NLS_SYNTHESIS_TIMEOUT_MS` 设置。SIP 路由可在语音配置的 `streaming.aliyun-synthesis-timeout-ms` 中指定独立的等待上限。

试点用独立网关实例，分配独立 SIP、HTTP 和 RTP 端口范围。先把测试分机桥接到该实例，通过真实云和业务拨测后按 1、4、8 路逐步放量。回滚时先将新来电桥接到原实例，等新模式实例的 `/v1/sessions` 为空再停机。通过 `/actuator/prometheus` 查看阶段延迟、并发、失败与积压，使用 `/v1/sessions` 查看逐通话的语音状态。

### MOSS Live 试点

向独立网关进程注入 `MOSS_API_KEY`，应用与 FreeSWITCH 同机时可用以下备用端口。音色、人设、指令和固定模型版本的配置见 [.env.example](.env.example)。本机使用 `.local/moss-realtime.env` 时，填入密钥后执行 `source .local/moss-realtime.env` 即可加载配置。

```bash
SPEECH_MODE=moss-realtime HTTP_PORT=8089 SIP_PORT=5071 RTP_MIN_PORT=40200 RTP_MAX_PORT=40399 \
  java -jar target/mjsip-media-gateway-0.1.0-SNAPSHOT.jar
```

在 FreeSWITCH 测试 context 将测试分机桥接至 `127.0.0.1:5071`。接通后由来电方开口，验证连续两轮以及播报期间插话。先验收一通，再验收账号额度内的三通并发，记录首个可听回复和旧播报停止的时间。回切时先恢复测试分机原路由，再等 `/v1/sessions` 为空后停止试点实例。每通连接计入 MOSS 的会话额度和用量。 [MOSS 模型限额和计费](https://platform.moss.cn/docs/models/moss-live/)

</details>

<details>
<summary>FreeSWITCH 接入、桥接和 NAT 边界</summary>

## FreeSWITCH 接入

在测试 context 引用 [dialplan XML](examples/freeswitch/dialplan-speech-gateway.xml)，通过 `fs_cli -x reloadxml` 重载，拨 `9900`。XML 同机默认桥接至 `127.0.0.1:5070`，跨主机时改为网关可达地址。SIP 与 RTP 的监听地址通过 `SIP_BIND_IP`、`RTP_BIND_IP` 配置，Contact 和 SDP 对外地址通过 `SIP_ADVERTISE_IP`、`RTP_ADVERTISE_IP` 配置。

示例只在网关侧 B 腿调整 FreeSWITCH 的 RTP 处理。`rtp_manual_rtp_bugs=IGNORE_MARK_BIT` 和 `rtp_autoflush_during_bridge=false` 减少短回复起声时清掉的音频。应答时执行 `jitterbuffer pause`，使 FreeSWITCH 1.11.3 在合成本地舒适噪声后仍可转发随后到达的同时间戳语音。网关侧链路需要启用 FreeSWITCH 抖动缓冲时，移除示例的 `execute_on_answer_speech_gateway` 并重新验收该链路。

两腿使用同一种 G.711 编码时，可在该路由启用示例里的 `proxy_media=true`，并将网关设为 `RTP_IDLE_KEEPALIVE=true`。RTP 代理直接传递媒体包。SIP ACK 后，下行每空闲约 250 毫秒，网关发送一帧 20 毫秒静音，使代理在主叫挂断时及时退出媒体读取。该网关选项默认关闭。需要 FreeSWITCH 转码、录音或注入保持音乐时，使用正常媒体模式。

受信内网使用单路 IPv4 RTP/AVP。PCMU/PCMA 可接收 10、20、30、40 ms，内部和下行固定 20 ms。带外 DTMF 协商 `telephone-event`，RTCP 用 RTP+1。MjSIP 处理事务、应答重传、ACK、应答前 CANCEL 和 BYE。对话内 re-INVITE 和 UPDATE 可变更登记的 RTP 端点、G.711 包长或媒体方向，沿用原编码和业务会话。见[媒体协商与回环自检](docs/architecture/transport.md)。需要认证、TLS、SRTP、IPv6 或 NAT 时，按目标部署另接可信信令/媒体边界。

SIP 双向通话接通后，持续 `RTP_TIMEOUT_SECONDS`（默认 30 秒）未收到 RTP 包时，网关会结束通话并回收资源。携带静音音频的 RTP 包也算活动。对手工创建的 RTP 会话仍通过 REST 关闭。

</details>

<details>
<summary>SIP 建呼容量、就绪检查与资源回收</summary>

## SIP 建呼容量

SIP 和 REST 共用 RTP/RTCP 端口对配额。默认端口池 40000–40199 提供 100 个名额。媒体回收完成后归还名额，模型和 Agent 继续在独立工作池清理。确认媒体已关闭、回调已退出后，业务清理调用结束即释放会话 ID 和 Call-ID。业务清理异常仍计入 `speech.gateway.cleanup.failed`，媒体关闭失败则保留相关名额。网关同时限制保留的会话记录数，默认上限为 200。配额或队列已满时返回 503。单个 SIP/UDP socket 接收入站报文并按 Call-ID 分发。每个信令分片拥有独立的 MjSIP 事务、对话和定时器，同一通话的请求、重传和响应在同一线程处理。媒体和语音后端初始化由独立建呼池执行，ACK 通知由每通电话的媒体回调线程处理。

| 配置项 | 默认 | 用途 |
| --- | ---: | --- |
| `gateway.sip.signaling-shards` | 4 | 单个 SIP 端口内的 MjSIP 信令分片数，范围 1–8；可通过 `SIP_SIGNALING_SHARDS` 配置，设为 1 可使用串行信令模式 |
| `gateway.setup.workers` | 4 | SIP 和 REST 共用的建呼工作线程数 |
| `gateway.setup.queue-capacity` | 128 | 等待本地初始化的最大任务数 |
| `gateway.setup.local-timeout-ms` | 2000 | 本地初始化期限，含工作池排队 |
| `gateway.setup.sip-timeout-ms` | 15000 | 从提交建呼到 SIP 最终应答的期限，含模型就绪等待 |

SIP UDP 监听失败时，就绪状态降级，独立任务按原绑定地址和端口重试。停服先停止投递新报文，最多等待 5 秒处理已入队的 SIP 报文并清理对话，再关闭端口。

`speech.gateway.setup.duration` 按阶段记录 SIP 排队、本地初始化及清理耗时。`speech.gateway.media.open.duration` 分别记录建呼锁等待、持锁时间、SDP 解析和端口绑定的 P95 与 P99。`speech.gateway.media.slots.used`、`speech.gateway.setup.queue.depth`、`speech.gateway.cleanup.queue.depth` 和 `speech.gateway.cleanup.business.queue.depth` 用于定位配额和两类清理队列积压。媒体关闭、等待回调退出和业务清理任一阶段超过 2 秒时，`speech.gateway.cleanup.overdue` 按阶段计数，清理继续执行。

使用含 Media Core 分片的 JAR 时，可运行 `tests/media/run-sip-rtp-concurrency.sh 1800 4`。探针通过回环 SIP 建立 50 路双向 G.711 长通话，每秒发起 20 次短呼叫，并验证慢建呼及混音停顿的影响范围。四个媒体分片使用 JVM 可见至少 8 个 CPU，实验端口见探针源码。

`curl --fail http://127.0.0.1:8088/healthz` 检查 SIP、建呼服务和媒体就绪状态，`/actuator/health/readiness` 使用相同检查。共享 UDP 调度器停止、任一 UDP selector 连续 2 秒未完成轮询，或所有媒体分片失去就绪时，就绪检查返回 503。新建 SIP／REST 会话会拒绝不可用的 UDP 传输。通过 `udpTransport` 和 `speech.gateway.media.udp.ready` 查看共享传输状态。`/actuator/health/liveness` 仍单独报告应用存活状态。`/healthz` 同时报告当前可用媒体名额和是否接受新呼叫，正常满载保留 HTTP 200。启用云模式时，健康检查仍以本地网关为范围。默认 SIP/UDP 为 `127.0.0.1:5070`，RTP/RTCP 使用 `40000–40199`。

</details>

<details>
<summary>9904 和 9900 来电降噪</summary>

## 9904 和 9900 来电降噪

上行降噪默认关闭。macOS arm64 可用 `./scripts/build-uplink-denoise.sh` 独立构建动态库。只有显式开启的路由使用降噪，加载或处理失败时本通回到原声。见[部署、采音、Live 文字委派与回退](docs/deployment/optional-media.md)和[直连回归入口](docs/verification/README.md#可选媒体与直连验证)。

</details>

<details>
<summary>SIP、RTP、FreeSWITCH 与实时语音回归测试</summary>

## 回归测试

- `./scripts/mvnw test` 运行 Java 测试和 Media Core 回环测试。
- `SIP_ANSWER_DELAY_MS=700` 启动网关后执行 `tests/sipp/run.sh`。可以只传指定场景名，`SIP_TARGET` 可指定目标。延时用于确定性执行应答前 CANCEL。多路并发示例为 `SIPP_CALLS=24 SIPP_RATE=12 SIPP_PARALLEL=8 tests/sipp/run.sh pcma`。
- `tests/media/run.sh` 在备用端口启动网关，分别对 ASR/TTS 和 Realtime 启动本机协议服务，拨打 SIP、交换实际 PCMU RTP 并检查可听下行和挂断回收。测试只使用合成音频，本地 fixture 使用空 API 密钥。

- 安装 FreeSWITCH 后运行 `tests/freeswitch/run-local.sh`，通过隔离的 Sofia profile 按实际示例拨打 `9900`，再执行两种模型模式的 RTP 回环。脚本可通过 `FREESWITCH_BIN`、`FREESWITCH_CLI`、`FREESWITCH_MODULE_DIR` 使用其他安装路径。

新增的电话场景用 `tests/media/run.sh --expanded` 或 `tests/freeswitch/run-local.sh --expanded` 执行。见 [场景和验收条件](tests/PHONE_SCENARIOS.md)。

RTP 代理与空闲保活组合通过 `tests/freeswitch/run-local.sh --proxy-media --expanded` 验证。

腾讯 ASR 与阿里普通 TTS 回归命令如下。

```bash
tests/media/run.sh --expanded streaming-cascade
tests/freeswitch/run-local.sh --expanded streaming-cascade
tests/media/run.sh moss-interpret
tests/media/run.sh --expanded moss-realtime
tests/freeswitch/run-local.sh --expanded moss-realtime
```

`tests/media/run.sh --expanded openai-live` 使用本机协议服务验证 24 kHz 音频、SIP 启动失败、断线、媒体隔离及挂断回收。

`openai-live-client` 按通话维护转写、业务上下文和播放状态。收到新委派后立即清理旧 Agent 播放队列，取消旧工作，并在收到转写后启动新任务。Live 在等待期间可直接出话。Agent 送出首帧时获得下行播放权，网关继续把用户 PCM 送入 Live。开始、播完和打断通过 `session.instructions.append` 通知 Live。Luna 历史保留已完整送出的助手句子。触发旧任务打断的委派保留 1.5 秒接收迟到转写，并按语音时间分开附和与改口。

`tests/media/run.sh openai-live-client` 在本机仿真 Live、Luna 和阿里 TTS，经真实 SIP/RTP 验证新旧语音切换、转写延迟及双通话隔离。验证云端路径需另行部署拨测客户端。

Live 与 Live Client 每路由共用四个基于 NIO selector 的上行调度分片。正常会话每 20 ms 发送语音或静音。WebSocket 有写入在途时跳过当次发送，恢复后继续按节拍发送，以电话 PCM 采集时间为起点，常态发送前丢弃帧龄达到 120 ms 的 PCM。Live Client 外部打断后建立新 Live 会话，最多保留切点后 10 秒输入。连接就绪后分批补送，每条消息最多 80 ms PCM，排空并结束恢复期后回到常态节拍。控制消息独立排队并优先发送。单次 WebSocket 文本写入 2 秒未完成时，连接关闭，语音状态变为 `unavailable`，原因为 `live_send_timeout`。指标 `speech.gateway.live.audio.tick.late`、`speech.gateway.live.audio.tick.missed`、`speech.gateway.live.audio.input.dropped` 与 `speech.gateway.live.audio.send.dropped` 按被叫和音频分片记录，分别用于观察节拍延迟、错过的节拍、淘汰的输入帧和因写入在途而跳过的发送。

</details>

## 第三方依赖

MjSIP 与 Media Core 分别带有 GPL 和 AGPL 许可证。公开版本提供网关源码及媒体补丁。模型权重、凭据、运行档案和第三方运行库由使用者自行准备。相关依赖保留各自的许可要求。分发组合制品前请核对上游许可证和相应授权。
