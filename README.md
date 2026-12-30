# MjSIP × RestComm Media Core 语音网关

[技术文档](docs/README.md) · [Java 语音中控与 Fish ATD 架构图](docs/architecture/README.md) · [接口协议](docs/atd-cascade.md) · [部署与配置](docs/deployment/README.md)

Spring Boot Java 21 应用。MjSIP 接收 FreeSWITCH 的 SIP/UDP 信令，RestComm Media Core 管理 RTP/RTCP 音频、PCMU/PCMA、抖动缓冲和事件型 DTMF。服务可把每通电话接入分别调用的 ASR 与 TTS，或接入端到端语音模型。

[本机双入口与呼叫控制实验](docs/direct-local.md)支持浏览器 WebRTC 和 SIP 电话共用会话与媒体资源。默认关闭，启用方式、分机登记、转接、录音与回退见专项说明。

## 公开发行版

[发布记录与源码下载](https://github.com/lovezhl456-sys/mjsip-media-gateway/releases) · [Voice Trace SDK v0.1.2](https://github.com/lovezhl456-sys/voice-trace-sdk/tree/v0.1.2) · [验证指南](docs/verification/README.md) · [发布与反馈](CONTRIBUTING.md)

此仓库按版本同步经过验证的源码。需要复现特定版本时，请下载对应的 Release 或签出其标签。Maven 的 `0.1.0-SNAPSHOT` 是工程内部构建版本，Git 标签用于识别每次公开发布。

- **最小运行路径**在本地启动 Java 网关，使用默认的 `external` 模式。基础构建和回环测试无需云服务密钥。
- **本地语音对话**需要额外准备 [Fish ATD 与语音推理服务](inference/README.md)、[MySQL 专库](deploy/mysql/README.md)和文字模型出口。TEN Q4、WebRTC VAD 与说话人识别均为选配，参见[部署说明](docs/deployment/README.md)。
- **通话诊断界面**随 [console](console/) 源码发布。按[诊断站点部署](docs/deployment/diagnostics.md)配置站点，可查看部署指南与系统架构。文档中的回环地址都指向读者本机。日常 9989 的受管安装示例需要额外的模型网关服务，独立部署使用本仓库提供的入口。

## 构建与启动

先按[依赖清单和干净检出构建](docs/deployment/reproduce.md)准备 JDK 21、Maven 3.9、Voice Trace SDK 和固定版本的媒体源码。在独立构建目录执行 `clean`，避免清理部署制品。首次运行时在空白父目录准备三个同级工程。若使用已有源码，请直接核对相应版本。

```bash
git clone https://github.com/lovezhl456-sys/mjsip-media-gateway.git
git clone --branch v0.1.2 --depth 1 https://github.com/lovezhl456-sys/voice-trace-sdk.git
git clone https://github.com/RestComm/media-core.git
git -C media-core checkout --detach 07b8703343708599f60af66bae62aded77ee81b5
cd mjsip-media-gateway
```

在中控仓库根目录执行以下命令。

```bash
export MEDIA_CORE_SOURCE="${MEDIA_CORE_SOURCE:-$PWD/../media-core}"
export MAVEN_REPO_LOCAL="${MAVEN_REPO_LOCAL:-$PWD/.m2/repository}"
./scripts/bootstrap-mjsip.sh
bash -c 'source scripts/toolchain.sh && exec ./scripts/bootstrap-media-core.sh'
bash -c 'source scripts/toolchain.sh && bash ../voice-trace-sdk/build.sh "$MAVEN_REPO_LOCAL"'
./scripts/mvnw clean verify
bash -c 'source scripts/toolchain.sh && exec java -jar target/mjsip-media-gateway-0.1.0-SNAPSHOT.jar'
```

Media Core 源提交为 `07b8703343708599f60af66bae62aded77ee81b5`，默认读取相邻的干净 `../media-core`。bootstrap 在临时导出的源码上应用兼容补丁，安装 RTP 和 G.711 模块到项目的 `.m2/repository`。MjSIP 从其公开源码提交 `1d69f38e00b486411108700dcc96716fd4ff35ca` 构建 `org.mjsip:mjsip-sip:2.0.6-SNAPSHOT`。[MjSIP 上游](https://github.com/haumacher/mjSIP/tree/1d69f38e00b486411108700dcc96716fd4ff35ca)

`curl --fail http://127.0.0.1:8088/healthz` 检查 SIP、建呼服务和媒体就绪状态，`/actuator/health/readiness` 使用相同检查。共享 UDP 调度器停止、任一 UDP selector 连续 2 秒未完成轮询，或所有媒体分片失去就绪时，就绪检查返回 503。新建 SIP／REST 会话会拒绝不可用的 UDP 传输。通过 `udpTransport` 和 `speech.gateway.media.udp.ready` 查看共享传输状态。`/actuator/health/liveness` 仍单独报告应用存活状态。`/healthz` 同时报告当前可用媒体名额和是否接受新呼叫，正常满载保留 HTTP 200。启用云模式时，健康检查仍以本地网关为范围。默认 SIP/UDP 为 `127.0.0.1:5070`，RTP/RTCP 使用 `40000–40199`。

## 9904 和 9900 来电降噪

上行降噪默认关闭。macOS arm64 可用 `./scripts/build-uplink-denoise.sh` 独立构建动态库。只有显式开启的路由使用降噪，加载或处理失败时本通回到原声。见[部署、采音、Live 文字委派与回退](docs/deployment/optional-media.md)和[直连回归入口](docs/verification/README.md#可选媒体与直连验证)。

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

## FreeSWITCH 接入

在测试 context 引用 [dialplan XML](examples/freeswitch/dialplan-speech-gateway.xml)，通过 `fs_cli -x reloadxml` 重载，拨 `9900`。XML 同机默认桥接至 `127.0.0.1:5070`，跨主机时改为网关可达地址。SIP 与 RTP 的监听地址通过 `SIP_BIND_IP`、`RTP_BIND_IP` 配置，Contact 和 SDP 对外地址通过 `SIP_ADVERTISE_IP`、`RTP_ADVERTISE_IP` 配置。

示例只在网关侧 B 腿调整 FreeSWITCH 的 RTP 处理。`rtp_manual_rtp_bugs=IGNORE_MARK_BIT` 和 `rtp_autoflush_during_bridge=false` 减少短回复起声时清掉的音频。应答时执行 `jitterbuffer pause`，使 FreeSWITCH 1.11.3 在合成本地舒适噪声后仍可转发随后到达的同时间戳语音。网关侧链路需要启用 FreeSWITCH 抖动缓冲时，移除示例的 `execute_on_answer_speech_gateway` 并重新验收该链路。

两腿使用同一种 G.711 编码时，可在该路由启用示例里的 `proxy_media=true`，并将网关设为 `RTP_IDLE_KEEPALIVE=true`。RTP 代理直接传递媒体包。SIP ACK 后，下行每空闲约 250 毫秒，网关发送一帧 20 毫秒静音，使代理在主叫挂断时及时退出媒体读取。该网关选项默认关闭。需要 FreeSWITCH 转码、录音或注入保持音乐时，使用正常媒体模式。

当前为受信内网单路 IPv4 RTP/AVP，20 ms PCMU/PCMA，带外 DTMF 协商 `telephone-event`，RTCP 用 RTP+1。MjSIP 处理事务、应答重传、ACK、应答前 CANCEL 和 BYE。当前中途变更媒体的 re-INVITE 返回 488，保留已有对话。需要认证、TLS、SRTP、IPv6 或 NAT 时，按目标部署另接可信信令/媒体边界。

SIP 通话接通后，持续 `RTP_TIMEOUT_SECONDS`（默认 30 秒）未收到 RTP 包时，网关会结束通话并回收资源。携带静音音频的 RTP 包也算活动。对手工创建的 RTP 会话仍通过 REST 关闭。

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

`tests/media/run.sh openai-live-client` 在本机仿真 Live、Luna 和阿里 TTS，经真实 SIP/RTP 验证新旧语音切换、转写延迟及双通话隔离。浏览器可用 [9903 拨测](http://127.0.0.1:8080/mjsip-call-test/) 验证云端路径。

Live 与 Live Client 每路由共用四个基于 NIO selector 的上行调度分片。正常会话每 20 ms 发送语音或静音。WebSocket 有写入在途时跳过当次发送，恢复后继续按节拍发送，以电话 PCM 采集时间为起点，常态发送前丢弃帧龄达到 120 ms 的 PCM。Live Client 外部打断后建立新 Live 会话，最多保留切点后 10 秒输入。连接就绪后分批补送，每条消息最多 80 ms PCM，排空并结束恢复期后回到常态节拍。控制消息独立排队并优先发送。单次 WebSocket 文本写入 2 秒未完成时，连接关闭，语音状态变为 `unavailable`，原因为 `live_send_timeout`。指标 `speech.gateway.live.audio.tick.late`、`speech.gateway.live.audio.tick.missed`、`speech.gateway.live.audio.input.dropped` 与 `speech.gateway.live.audio.send.dropped` 按被叫和音频分片记录，分别用于观察节拍延迟、错过的节拍、淘汰的输入帧和因写入在途而跳过的发送。

MjSIP 与 Media Core 分别带有 GPL 和 AGPL 许可证。公开版本提供网关源码及媒体补丁。模型权重、凭据、运行档案和第三方运行库由使用者自行准备。相关依赖保留各自的许可要求。分发组合制品前请核对上游许可证和相应授权。
