# MjSIP 语音网关 v1 合同

本文记录网关的接口和架构边界。本合同继续约束原有 v1 接口。相邻的 `../speech-gateway` Go POC 独立维护，Media Core 的修改方式见 [合并门槛](CONTRIBUTING.md#合并门槛)。

## 产品边界

- FreeSWITCH 通过 SIP/UDP 和单路 IPv4 SDP 建立 `sendrecv` 媒体腿。
- Media Core 的 `AudioChannel` 真实持有 RTP/RTCP socket、音频通道、RTP 时钟与按键事件。每条接收腿在原固定缓冲和 `AudioPacketEngine` 之间二选一。
- Gateway 通过每会话 `AudioSplitter` 连接电话 `AudioChannel` 与 Agent PCM source/sink。
- Agent、ASR、TTS、EOU、TEN 通过网关自有端口收发 PCM。保留原有边界，禁止引入 MGCP、FreeTTS 或旧 JSR-309 适配层。
- 每会话持有单调递增的 `generation`。打断会清空尚未取走的旧音频，并使正在混音、转码或等待发包的旧代次帧失效。打断成功返回后，网关的新 UDP 提交只接受当前代次。此前已交给 UDP 的包仍可能在网络、交换机或终端缓冲中播放。

## 技术基线

- Java 21，Spring MVC/Tomcat。[父工程](pom.xml)固定框架版本，[网关模块](src/pom.xml)声明媒体依赖和依赖边界，[Media Core 构建脚本](scripts/bootstrap-media-core.sh) 固定其源码提交。
- 电话主通道使用 8 kHz 单声道 PCM16，每帧 20 ms。基础 RTP 使用 PCMU/PT0 或 PCMA/PT8。可选[扩展媒体](docs/architecture/playback.md)支持 G.722/PT9、G.729/PT18 和动态 PT 的 Opus。单源宽带另保留同一帧的 16 kHz 副本。
- Agent 侧：PCM S16LE 单声道，8kHz 或 16kHz，默认 16kHz。

网关设置 `RTP_IDLE_KEEPALIVE=true` 后，从 SIP ACK 开始在下行空闲时约每 250 毫秒按协商格式补一帧 20 毫秒静音。真实音频优先。入站 RTP 超时仍按收到的 RTP 包判断。

`MEDIA_SCHEDULER_SHARDS` 默认 `1`，可配置为 `1`、`2` 或 `4`，且不得超过 `max(1, JVM 可用 CPU 数 / 2 向下取整)`。通话从媒体预留到资源回收固定归属一个分片。RTP 和独立 RTCP socket 使用各自的 Selector 轮询序列。Actuator 指标 `speech.gateway.media.shard.*` 和 `speech.gateway.media.udp.*` 提供分片占用、健康、阶段耗时、超期及 Selector 注册和轮询数据。

## REST 与媒体合同

- `POST /v1/sessions`：手动创建 RTP 会话。默认 PCMU。扩展包启用后还可指定 `G722`、`G729`、`OPUS`，手动 Opus 使用 PT111。
- 建呼和打断使用 JSON 的协议字段名。建呼的 `remote_rtp_address` 必填。`model_sample_rate` 和 `telephone_event_payload_type` 须为整数，不接收小数、布尔值、数字字符串、未登记字段、重复键或拼接的第二份 JSON。例子见[手工会话回归](tests/media/extended/session_contract.py)。
- 手工建呼先规范化 `call_id` 的首尾空白，校验远端、编码、电话事件负载和 8/16 kHz 采样率。非空 `call_id` 在未关闭时是幂等键。同参重试与首次创建均为 201，返回同一资源和 Location。可以省略 `id`，显式提供时必须与已有 ID 相同。默认编码为 PCMU，电话事件默认 PT 101，默认模型采样率取 Agent 配置。
- 入站初始协商与刷新共用有效编码清单。包长为 10、30 或 40 毫秒时仅允许 G.711，宽带优先也不会保留不兼容的 Opus。仅有扩展编码且包长不兼容时拒绝协商。
- 同键改变上述协商结果或试图复用 SIP 占用的键，返回 409 和 `{"error":"session_parameters_conflict"}`。非法采样率仍为 400。另一个键占用同一 ID 仍为 400。关闭中返回 503 和 `session_closing`，释放后可重建。空键不去重。SIP 的重传仍由原信令事务处理。
- `GET /v1/sessions`、`GET /v1/sessions/{id}`：列出或查询会话。
- `DELETE /v1/sessions/{id}`：关闭会话。已接通的 SIP 会话随后由网关发送 BYE。清理超过 6 秒时返回 HTTP 503，`error` 为 `cleanup_timeout`，后台继续回收，关闭期间保留会话 ID 和 Call-ID。可选诊断快照失败会单独记录，不阻断媒体关闭。媒体已关闭且媒体回调已退出时，业务清理异常仍会返回错误，会话 ID 和 Call-ID 可再次使用。
- `POST /v1/sessions/{id}/interrupt`：推进 generation 并清空旧音频。REST 或 Agent WebSocket 的外部打断成功后，切点前已解码但尚未投递的电话 PCM 不再送给 Agent 或模型。内部播放权切换和自然插话仍可连续收音。
- 打断可以省略正文、提交空对象或只给 `reason`。显式给出的 `generation` 须为当前代次加一的正整数。`null`、0、未知字段和不符合类型的值会被拒绝，错误不会换代。REST 错误返回 400，媒体 WebSocket 返回 `error`，合法请求返回 `generation_changed`。兼容的转写双字段仅用于 `transcript`。
- Live Client 外部打断会退役旧上游连接。新连接仅继承已交付的对话历史，切点后的语音按采集顺序补送，超过缓存边界显式报错。浏览器探针收到打断事件后静音，在本代首次播放的带内标记到达后恢复。
- `GET /v1/sessions/{id}/media`：升级为单客户端 WebSocket。
- `/actuator/health`、`/actuator/prometheus`：健康与 Micrometer 指标。

普通 `openai-live` 由模型处理电话语音插话。外部强制打断不推进 generation。REST 返回 HTTP 409，Agent WebSocket 返回 `error` 事件，错误码为 `live_interrupt_unsupported`。

`openai-live-client` 接受 REST 和 Agent WebSocket 打断。打断会撤销当前委派，包括仍在等待 Luna 或 TTS 的任务。通话继续接收上行音频，后续新委派可正常播报。

`GET /v1/sessions` 及单会话响应的 `speech_status` 独立于 SIP 通话状态。其 `state` 为 `waiting_agent`、`connecting`、`ready`、`degraded` 或 `unavailable`。失败响应中的 `reason` 是可用于程序判断的原因代码。`ready` 表示当前语音链路可接收输入。级联服务在首次发起 HTTP 请求前即可接收输入。

下行播放队列溢出时，`speech.gateway.outbound.queue.drops` 计入被淘汰的旧帧和被拒绝的新帧。一帧为 20 ms。主动打断清理不计入此指标。

WebSocket binary message 沿用原 POC 的 28-byte 大端头部，PCM payload 为 S16LE：

| Offset | Size | 字段 |
|---:|---:|---|
| 0 | 1 | version = 1 |
| 1 | 1 | type：1=input_audio，2=output_audio |
| 2 | 1 | encoding = 1（PCM S16LE） |
| 3 | 1 | flags = 0 |
| 4 | 4 | generation |
| 8 | 4 | sequence |
| 12 | 8 | timestamp_ns |
| 20 | 4 | sample_rate |
| 24 | 4 | payload_length |

控制事件采用 JSON 文本，类型为 `session_started`、`interrupt`、`generation_changed`、`dtmf`、`transcript` 和 `error`。

`transcript` 过渡期发送两个同值的 ID 字段。新客户端读 `session_id`，兼容旧网关时回退到 `sessionId`，对不识别的附加字段应允许跳过。解码合同样本时两个字段不一致会被拒绝。其他消息的字段保持原样。

```json
{"type":"transcript","session_id":"demo","sessionId":"demo","generation":2,"text":"示例"}
```

| 方向 | binary | text |
|---|---|---|
| Gateway → Agent | `input_audio` | `session_started`、`generation_changed`、`dtmf`、`transcript`、`error` |
| Agent → Gateway | `output_audio` | `interrupt` |

浏览器 WebSocket Origin 默认仅允许 `http://127.0.0.1:*` 和 `http://localhost:*`；非浏览器 SDK 通常不携带 Origin。一个会话只允许一个 Agent WebSocket。

Agent 下行消息可以跨消息拼成一个 20 ms 音频帧。连接解除绑定或通话被打断时，网关丢弃该连接尚未组完的音频。

网关为每个 Agent WebSocket 最多排队 50 条发送消息。积压时先丢最早的待发音频，控制事件保持顺序。打断会清掉尚在队列里的旧音频。控制事件积压占满队列时，网关解除连接绑定并关闭 WebSocket，通话仍可重新绑定 Agent。

## SIP 与媒体协商

MjSIP 管理 SIP/UDP，支持入站 INVITE、ACK、应答前 CANCEL、BYE、OPTIONS、对话内 re-INVITE 和 UPDATE。协商为单路 IPv4 RTP/AVP，单声道。基础电话 PCMU/PCMA 上行支持 10、20、30、40 ms，内部播放与下行保持 20 ms。扩展包支持 G.722、G.729 和 `opus/48000/2`，按[线路策略](docs/deployment/configuration.md)选择。动态 telephone-event 采用 8 kHz，Opus 优先用同时提供的 48 kHz 事件。RTCP 使用 RTP+1。同源刷新可保留已选格式、事件映射和业务会话并更换许可端点、G.711 接收包长或方向。重复声明未选中的备选按键时钟不改变已选映射。不兼容的带 SDP 的 UPDATE 与 re-INVITE 均返回 488，原会话继续。详见[对话内换端与保持](docs/architecture/transport.md#对话内换端与保持)。

配置 `gateway.routing.routes` 后，同一 SIP/UDP 端口按初次 INVITE 的 **Request-URI 用户部分**选择分机。FreeSWITCH 桥接目标示例为 `sofia/telephone/9910@127.0.0.1:5070`。未配置的被叫返回 404。已建立的 SIP 对话沿用创建时的路由，REST 直接建会话仍使用全局模式。SIP 分流会话在 REST 快照中提供 `called_number`。

分机须指定语音 `mode`，可指定 `profile`、`sample-rate`、`idle-keepalive` 及 `rtp-timeout-seconds`。独立供应商配置写在 `gateway.routing.profiles.<名称>` 的 `streaming` 和 `live` 对象里，缺省的对象沿用全局对应配置。未配置分机表时沿用单模式运行和现有 SIP 行为。

```yaml
gateway:
  routing:
    routes:
      "9901":
        mode: external
        sample-rate: 8000
      "9904":
        mode: order-lookup
        idle-keepalive: true
```

所有分机共用通话准入、媒体调度分片和 RTP/RTCP 端口池。级联与 MOSS 的连接占用指标可按 `called_number` 查询。

固定 SDP 对端晚于首个 RTP 包开始监听时，UDP 返回的端口不可达只影响该次发送。中控在原 RTP 端口继续收发，同一 SIP 对话可以恢复。每通电话保留独立且有序的 RTP 发送队列，媒体工作线程可以继续处理其他通话。

收音时，抖动缓冲按连续的 RTP 时间戳排序，允许跨 32 位回绕的语音包乱序到达。RTCP 按 16 位 RTP 序号回绕统计接收进度，计算抖动时也使用回绕后的时间差。

媒体周期名义间隔为 20 ms。调度延迟后沿用原计划追赶，相邻两轮的开始至少相隔 10 ms，每轮完成到下轮开始给异步回调至少 2 ms。网络收发队列按原有独立时钟运行。该约束防止连续补跑挤掉交接时间，不保证慢回调一定在窗口内结束。

出站音频按网关的 20 ms 播放周期生成 RTP 时间戳，每通电话使用随机初始时间戳和序号。空闲期间采样时钟继续推进，序号保持原位；恢复发包时设置起声标记。

每通电话的 RTP 发送端对相邻音频包保留至少 10 ms 的发送间隔。尚未到允许时刻的帧按序等待，共享媒体线程继续处理其他通话。打断时清除旧代待发帧。启用 SIP RTP 空闲保活时，接通后的前两个媒体轮次先发静音，已排队的有声帧随后按序发送。

调度补跑时，距离该通电话上次实际发包不足 10 ms 的周期会推迟下行取帧，音频保留在原队列。延期周期不额外推进下行 RTP 采样时钟。

已确认的 SIP 对话在 `RTP_TIMEOUT_SECONDS` 内没有收到 RTP 包时由网关结束。收到静音 RTP 时继续保持通话。

## 语音服务模式

- external 模式使用上述 WebSocket 音频协议。
- cascade 模式按本地语音段请求 ASR/TTS，识别文本以 Gateway → Agent 的 JSON `transcript` 事件发布。
- realtime 模式通过模型 WebSocket 发送和接收 24 kHz PCM，基础电话端走 8 kHz G.711。
- moss-realtime 模式以双向 16 kHz PCM 独立连接 MOSS Live。
- streaming-cascade 模式以 8 kHz PCM 接腾讯和阿里，中间经业务 JSON-RPC 与 NDJSON 流。
- cascade 和 realtime 模型回复每通电话最多保留 30 秒待播放音频，与 Agent 缓冲限额独立。级联 TTS 收到音频后即可排队，由 RTP 按 20 ms 播放；下载完成但仍有积压时，来电方插话也会清掉旧回复。
- Realtime 队列满时，已排队的开头继续播放，网关停止接收同一回复的后续帧，取消仍在生成的回复，并报告 `realtime_playback_overflow`。下一次中断按实际发出的前缀截断模型音频。
- 所有语音模式共用 generation。中断推进 generation 并清理网关等待播放的 PCM。
- Realtime 中断会取消仍在生成的回复，并按音频项截断 `content_index: 0` 中尚未送出的内容。截断点以网关成功发送的连续 RTP 音频为依据，尚未发送时为 0，已完整发送的已完成回复无需截断。电话对端的实际播放位置取决于网络和终端缓冲。

Realtime 会等待模型确认会话配置，最多 10 秒。初始化失败的 SIP INVITE 收到 503。已接通后模型 WebSocket 终止时，网关结束该 SIP 对话。手动创建的 RTP 会话可通过 `speech_status` 观察失败，再由调用方决定何时关闭。级联单轮 HTTP 请求失败时保持通话，后续成功轮次恢复为 `ready`。

级联语音模式可以同时处理 8 个轮次，另外最多排队 32 个。启用分机分流时，各分机分别保留这一预算。队列满时，当前轮次被拒绝，会话标记为 `degraded`，原因是 `speech_worker_overloaded`。

配置 `SPEECH_REPLY_URL` 后，网关向业务回复服务 POST `{"text":"识别内容"}`，读取 `{"text":"回复内容"}`。请求头 `X-Gateway-Session-Id` 对应网关会话 ID，`X-Gateway-Turn-Id` 是该轮的唯一 UUID，可用于关联同一通电话的多轮请求及去重。

Live Client 的电话上行将 8 kHz 音频带限插值为 24 kHz。每个电话采样点的位置与总时长保持一致。外部打断换连期间，缓冲同时保留语音帧与两段语音之间缺省的媒体周期，恢复后按顺序补送。第一次 WebSocket 握手超时且尚未发送会话命令时，可在原有就绪时限内重试一次。已打开的会话继续受原有就绪与写入时限约束。

## MOSS Live

启用 `SPEECH_MODE=moss-realtime` 后，每通电话先加入 MOSS 会话并确认媒体配置，再应答 SIP。`MOSS_REALTIME_URL` 默认是 `wss://api.mosi.cn/v1/realtime`，由网关追加 `MOSS_MODEL` 查询参数。密钥通过握手请求头传入。非加密 WebSocket 仅支持本机测试目标。默认每实例最多占用 3 个连接名额，含握手和关闭中的连接。

上行每 20 ms 发送 16 kHz 单声道 S16LE，空闲时发送 640 字节零值 PCM。下行以 `response.audio.context` 关联音频片段，通过 RTP 成功发包回调确认连续播放前缀。每片全部发出后发送 `playback.chunk.completed`，在收齐回复并发完 RTP 后发送 `playback.completed`。收到 `response.audio.stop` 时清理指定回复，`playback.stopped.played_audio_ms` 仅计算首个未完成片段已发出的样本。网关回执不包含对端播放缓冲信息。 [MOSS Live 接口参考](https://platform.moss.cn/docs/reference/moss-live/)

Agent WebSocket 可订阅既有观察事件。外部发送下行音频或指示打断时，Agent 收到 `error` 事件，REST 手动打断返回 HTTP 409，错误码均为 `moss_playback_control_conflict`。用户最终转写沿用 `transcript` 事件，转写修订在 MOSS 后端处理。

连接和配置总时限 10 秒，接听前失败返回 SIP 503。下行待播超过 10 秒、待播 RTP 连续 1 秒无法推进、WebSocket 写入超过 2 秒以及连接异常都会将语音状态置为 `unavailable`。已接通 SIP 对话由网关发送 BYE。通过 `speech_gateway_moss_*` 指标观察连接数、配置耗时、下行首 RTP、停止到最后的 RTP、输入丢弃和关闭原因。

## MOSS 电话同传

`SPEECH_MODE=moss-interpret` 使用独立的 `/v1/realtime/interpret` WebSocket。每通接一个说话人。SIP INVITE 可带 `X-Mjsip-Translation: zh,en` 指定本通输入和译出语言，允许 MOSS 文档列出的 14 种语言。同种语言或未知代码返回 SIP 488。直接拨号省略该头时沿用英译中，浏览器手动拨号默认中译英。可用 `MOSS_INTERPRET_URL` 覆盖测试端点。模型和音色使用 `MOSS_MODEL` 与可选的 `MOSS_VOICE_ID`。上行是 `0x00` 开头的 16 kHz PCM，下行是协商好的 PCM。每句以 `run_id` 标识，实际发出的 RTP 驱动译文块和整句回执。 [官方同传协议](https://platform.moss.cn/docs/reference/moss-live/#同声传译)

本机拨测页在 SIP INVITE 携带随机 `X-Mjsip-Probe`，通过 `GET /v1/sessions/{id}/translation` 取当前通话字幕。原文按 `sourceTurn` 更新，译文按独立 `runId` 更新并用 `sourceTurn` 对齐原文，同一原文可对应多段译文。快照最多 64 项。挂断后会话和网关字幕快照一并回收，页面可查看该次通话最后收到的字幕。

## 腾讯 ASR + 阿里 TTS

业务服务的 HTTP 或 HTTPS 基地址来自 `SPEECH_REPLY_RPC_BASE`。如配置 `SPEECH_REPLY_RPC_TOKEN`，网关在三个请求中都发送 `Authorization: Bearer <token>`。

每个被采用的非空稳态识别结果调用一次 `POST /v1/speech/rpc`。检测到下一段语音时可立即打断旧播报。下一段若只返回空结果，上一句尚未处理的有效转写仍可发起回复。更新的有效稳态结果优先，已经处理或已被取代的结果不会重复发起请求。请求 ID 等于生成本轮时分配的 `turnId`，同一轮的重复创建应保持幂等。

```json
{"jsonrpc":"2.0","id":"<turnId>","method":"speech.reply.start","params":{"turnId":"<turnId>","sessionId":"<sessionId>","generation":1,"text":"请问营业时间？"}}
```

业务服务应在 2 秒内确认任务登记，响应 HTTP 200 与以下 JSON。业务可以在网关订阅文本时启动模型生成。

```json
{"jsonrpc":"2.0","id":"<turnId>","result":{"accepted":true}}
```

随后网关请求 `GET /v1/speech/replies/{turnId}/stream`。响应为 HTTP 200、`Content-Type: application/x-ndjson; charset=utf-8`。每个事件占一行，每次写入后立即刷新。业务应尽早结束第一句或第一个可自然停顿的短句，让 TTS 在完整答复生成前开播。

```jsonl
{"type":"delta","text":"您好，今天正常营业。"}
{"type":"delta","text":"营业时间是上午九点到下午六点。"}
{"type":"done"}
```

网关将各段 `delta` 拼接，遇到句号、问号、感叹号、分号或换行等句界时，把完整短句一次交给阿里普通语音合成。单轮内合成任务按文本顺序执行，各任务的 8 kHz PCM 边收边播。`done` 同时提交无结束标点的尾句。中文首句宜用 `。`、`？` 或 `！` 结束。

业务失败以 `{"type":"error","code":"model_failed"}` 结束。无结束事件就断开、非法响应 ID、文本流空闲超过 5 秒和流水线超过 45 秒均终止本轮。每轮文本最多 200 个 Unicode 字符，传输最多 64 KiB，单行最多 16 KiB。空白答复正常结束。

网关在插话、挂断或轮次故障时关闭文本流和阿里任务，并使用独立请求 ID 调用以下方法。业务收到取消或检测到订阅连接断开时应停止上游生成。取消和登记可能交错，业务须保留短期取消记录，避免迟到的登记重新启动任务，并定时回收无人订阅的任务。

```json
{"jsonrpc":"2.0","id":"<requestId>","method":"speech.reply.cancel","params":{"turnId":"<turnId>"}}
```

腾讯连接确认成功后才接听 SIP。初次连接超时 5 秒，失败返回 503。接听后最多尝试两次重连，重连后只继续当前收音；耗尽后通话收到 BYE。阿里和业务失败仅结束当前轮。新的稳态结果仍可发起下一轮。

观测指标 `speech_gateway_streaming_latency_seconds` 按阶段记录耗时，`first_audible_rtp` 和 `speech_gateway_streaming_rtp_frames_total` 由实际 RTP 发送回执记录。语音起止点来自腾讯在音频流内报告的位置，指标反映网关侧时间，主叫端实拨另测。查看 `speech_gateway_streaming_calls`、`speech_gateway_streaming_replies` 和 `speech_gateway_streaming_events_total` 来核对通话清理、重连和播放积压。

## 模拟订单查询

`SPEECH_MODE=order-lookup` 使用腾讯 ASR 和阿里 TTS 收发电话音频，查询与回复文本由本地模拟场景生成。收到 SIP ACK 后播报采集说明。Media Core 将电话侧 RFC 4733 DTMF 交给本通查询状态，数字暂存，井号提交，星号清空。口述使用腾讯 ASR 的稳态文本，接受逐位读出的数字。已有未提交的按键时，先完成按键输入或用星号清空。

允许后 6 位或完整 13 位。测试订单为 `2026111907042`，可用后缀 `907042` 查到。查无记录及长度错误均播报后继续收号。模拟数据只在本地查询，通话结束时清除未提交的按键。拨测站默认用 9904 路由到此模式。

运行方式、测试和部署范围见 [README](README.md)。

## 拨测通话双声道录音

录音默认关闭。用 `gateway.recording.directory` 指定本地输出目录，并在
`gateway.recording.session-ids` 中列出要录的完整 `probe-<32 位小写十六进制>`
会话 ID。SIP 通过 `X-Mjsip-Probe` 传入该 ID。建议使用仅运行用户可写和读取的目录。
每个 ID 在新目录中只录一次。挂断后异步生成 `call.wav`、`frames.tsv` 和 `status.json`。
WAV 左声道是解码后的来电音频，右声道是网关成功发出的 G.711 音频解码结果。
两声道使用同一 8 kHz 时间轴，空档补静音。`frames.tsv` 记录网关相对时间、
WAV 采样位置和下行 RTP 序号、时间戳。录音状态和丢帧计数在 `status.json` 中。

`tests/media/run-recorded-live-load.sh JAR 输出根目录` 在隔离端口运行 100 路
五分钟负载并按事件索引清理常规录音。只将选出的异常片段、该通完整录音及其对应
网关录音移至该轮的 `review-recordings`，默认使用 35600–35859 端口，
可由第六个参数指定空闲池起点。
