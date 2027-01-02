# Java 与 Fish ATD 级联接口

[SpeechEvent](../src/main/java/com/remond/speechgateway/provider/atd/control/event/SpeechEvent.java)把外部语音消息解为识别、答复、合成和诊断事件。Java 控制模式的二进制 PCM 和兼容模式的 Base64 均按 PCM16 检查。非当前回答的音频先丢弃，已撤销的错误载荷不会触发新一轮失败。播放完成仍以实际发送回执为准。

[网页拨测协议](deployment/voice-test.md) `voice-test.v1` 用于浏览器与 Java 接入层之间的一通电话，文本为 SIP、受限播放事件或已启用剧本的通话按键，二进制为完整 G.711 RTP。它进入与原 SIP 电话相同的上行 PCM 接口。ATD、语音推理与原 Agent 的各自协议保持独立。

[总体架构](architecture/README.md) · [判轮规则](architecture/turns.md) · [播放控制](architecture/playback.md) · [连接参数](deployment/configuration.md)

## 媒体控制

[通话控制与信令](operations.md)在 Java 内处理。保持、人工接管或登记提示会撤销旧代次。过期播放回执不能确认当前预约。回切后重设判轮与输入窗口，保留已提交的业务事实。Python 推理协议不接受呼控命令。控制通知失败会作废旧代次和提示队列，使用新代次恢复一次，再次失败则请求结束。操作台能查看[恢复结果和发送证据](operations.md#判断控制失败后能否继续)。关闭时文字、推理任务、声学和媒体各自清理，未完成的用量清算继续执行。

电话侧[编码与缓冲](architecture/playback.md)在 Java 内处理。Fish 与本机识别仍使用 16 kHz、每 20 ms 640 字节 PCM16LE。补偿音在判轮侧替换为静音，主识别保持连续。弱声判轮副本和主识别增益互不复用。合成返回的 24 kHz 波形按当前通话代次和实际协商格式发送。过期回执不进入新一轮参考。

[按包长切帧和换端](architecture/transport.md)在网关完成。保持音乐、代次撤销前排队的帧和按键不能开启新话轮。均衡前端先用有发送回执的窄带参考定位回声和双讲，再用增益前的近端证据做融合判定。纯回声不承担起声证据，有可信近端残差时保留对话。原生宽带只沿处理一致的路径传递。识别、判轮和播放仍各自确认结果。

## Java 剧本分机

[业务剧本](playbooks.md)在 Java 控制模式下使用。原生电话继续协商 telephone-event，网页通话按键由本机连接按序递交。预备稿不修改场景，最终转写和按键才可更新输入。剧本批准固定话术，沿用合成队列、播放代次和分句回执，不增加 Python 协议或创建文字模型请求。接听前仍须核对推理、配置和额度。无剧本引用的分机继续使用原有回答策略。

## 可选 TEN 句末意见

[部署与模型](deployment/ten-turn.md) · [采纳条件](architecture/turns.md#可选的文本判轮)。`LocalTenModel` 用专用本机口令直连 `127.0.0.1:19384` 的 `POST /completion`。仅允许一条不超过 128 个 Java 字符单元的用户稿，拒绝控制字符与模板界定符。使用空 system、user 和 assistant 前缀，不附业务历史、音频或用户标识。温度 0，非流式，生成一个 token。

响应必须为 HTTP 200、JSON 单对象、模型别名 `ten-turn-q4`、未截断且只生成一个 token。内容只认 `finished`、`unfinished`、`wait`。超过 32 KiB、未知值、错误或超时都不作为判轮依据。不重试、不重定向，不复用回答模型的授权与代理。

## 可选声纹回环协议

[独立部署说明](deployment/caller-evidence.md)。Java 以 `POST /v1/speaker` 直连专用 IPv4 回环端口，类型为 `application/octet-stream`。前四字节是大端无符号参考字节数，之后依次为 16 kHz 单声道 PCM16LE 参考和当前语音，分别为 51200～128000 和 25600～128000 字节。响应为大端 float32 相似度。请求边界错误、无信号、服务忙分别拒绝。失败、超时、旧轮次或非有限数均按未知处理，不影响原始 ASR。VAD 在 Java 的原生边界内工作，不增加 ATD 数据帧字段。

## 本机诊断边界

[单通追踪](diagnostics.md)复用 Java 已接收的判轮和声学事件，额外记录受管席位、计时和发送回执。区分近端媒体位置、事件发生时刻和接收端实收。采用内部 UUID 关联账本，诊断记录不会生成新的模型上下文，不向判轮、推理或文字协议添加必填字段。未启用时无诊断写库任务。

## Java 控制模式

`MJSIP_ATD_CONTROL=java` 时使用以下推理接口。Java 持有话轮状态和识别窗口。模型进程只接收当前推理需要的音频或待合成文字。详见[职责划分](architecture/java-control.md)与[部署](deployment/java-control.md)。

`MJSIP_ATD_TURN_MODE` 只控制 Java 如何使用判轮通道。`required` 要求检测器和语音推理都可用。`dual` 可先在语音推理与必需配置就绪后开始收音，收到合法的 `ready` 才发送积存的检测帧。检测通道断开、错序、位置超前或正常运行时累计落后超过 1280 毫秒，本通仅用识别证据。握手通过但首拍慢时允许有限追赶，详情见[故障边界](architecture/atd-failures.md)。`asr` 跳过前两条 WS 接口。两种可独立运行的模式都按真实收音计算停顿，不伪造 `tick`，不改变识别和合成接口。旧语音控制协议保持双通道要求。

| 方向 | 传输与数据 | 约束 |
|---|---|---|
| Java → Fish | WS `/v1/atd/session?sr=16000`，每帧 640 字节 PCM16LE，另传 `playing` 布尔位 | 每路独立模型状态，前视 240 个采样点。模型先回 `ready` 并声明 `atd-detector/1` |
| Fish → Java | 每 320 毫秒返回 `tick`，包括 `k`、`end_ms`、`token`、`raw`、`agg`、`playing` 与概率 | Java 校验序号、采样位置、播放状态和标签，重新生成 `events`，不采用模型端传来的业务事件 |
| Java → 语音推理 | HTTP POST `/v1/asr` 或 `/v1/short-asr`，`application/octet-stream` | 16 kHz 单声道裸 PCM，最长 90 秒，返回 JSON 字段 `text`。Java 记录窗口编号、修订号和覆盖终点 |
| Java → 语音合成 | HTTP POST `/v1/tts`，仅传 `text`、`lang`、`speed` | zh 或 en，速度 1.0 或 0.7，最多 1,500 字符。返回 24 kHz 单声道裸 PCM，最长 36 秒 |
| Java → 文字服务 | `LanguageModel`，直连外部模型使用 HTTPS，本机统一入口使用回环 HTTP | 先通过模型绑定检查和 MySQL 预占。只传指令、文字与必要上下文。无直接播放权限 |
| Java → MySQL | JDBC，`VoiceStore` | 配置查询、版本比对、事务预占和幂等清算，不发送录音和文本 |
| Java → 可选本机承接语 | `PhraseSelector`，回环 POST `127.0.0.1:19382/completion` | 只提交当前普通问句和固定提示。独立口令，禁用重定向、自动重试和外部模型回退。输出限已安装短语或静默 |

声音端 `GET /health` 的可选字段 `asr_decode` 表示进程使用的主识别调度策略。`standard` 走标准推理，`deferred` 只在[适用短窗](../inference/README.md)内合并设备提交。识别请求的格式、授权和取消语义不变。

本机短语选择走 `voice-llm` 的独立协议。Java 仅接受别名 `phone-ack-05b`、结束标记 `stop_type=eos`、正文命中本次候选集的非流式响应。响应体上限 32 KiB，连接等待 80 ms，读取超时 420 ms。单项是否问句可用的原声为“我想想”和“稍等”，另有静默选项。并列、分步等问题保留完整候选集。未在本次候选集的响应和不可用的素材直接跳过。播放时仍通知 ATD 的 `playing`，但不生成正式分句、不触发 `delivery`，不更新对话历史。计时与让行由 Java 在本机执行。到期投递前再次核对当前请求是否已有文字，不需要短语选择器推测主回答何时结束。详见[让行条件](architecture/playback.md#短问应声和承接语)与[本机部署](deployment/experience.md)。

启用话题聚焦时，Java 内部请求可带 `flow_aware` 与 `answer_unfinished`。前者允许清理已撤销目标，后者表示上一轮被截断且尚无完整分句。权限检查保留原话，文字服务只接收整理后的消息。

`previous_field_undo` 表示上一轮在本通内已经实际回退某次条件修改。它只用于区分意向复述和继续办理。`aside_messages` 指向只从预约生成副本移除的旁支消息、已回退的口头编辑及其回声。`readback_preferences` 是可以完整还原条件时的变更字段名，不承载交易结果。上述控制字段不会传给语音推理进程，也不扩展兼容模式的 WebSocket 协议。

`VoiceChannel` 是通话内部的控制接口。Java 模式不建立 `/speech`，也不会把 `open`、`speech.reply.prepare` 或 `tts.start` 当作控制指令发给 Python。推理服务的 `GET /health` 要求 `protocol=atd-inference/1`、输入 16000、输出 24000。错误、空流或失效回包的处理见[运行状态](verification/README.md)。

Java 控制器内部的 `reply.local` 表示本通选择无需外部生成的固定答复。只有正式提交能产生 `reply.segment` 和 `reply.done`。`call.failed` 进入一次性提示或结束，`notice.pcm`、`notice.failed` 只属于本地提示。`delivery` 接收首个非全零帧回执或无声失败，每个正式回答只计一次。用户主动取消和撤销的草稿不计入连续失败。详见[故障状态图](architecture/atd-failures.md)。

本机隔离测试可从 `ATD_TIMING` 的 `model` 记录读取文字阶段，不会向推理服务发送新字段。这些进程内事件不扩展下面的兼容 WebSocket 协议。

### Java 内部判定与兼容边界

`ReplyPolicy.Plan` 持有同一轮的上下文和授权条件。Java 内部按提交版本记录的字段编辑、被撤回值和可撤销候选都不向推理服务开放写权限。撤回后从模型材料中移除失效目标，正式批准时复核候选分句，重新提出的有效条件按新版本处理。命中本地风险或撤回处理时，Java 直接给出可核实的答复，不调用文字模型。已发送的请求照常结算，结算结果只反映模型用量。普通首问可以在更新覆盖上复核，正式提交依旧要求定稿一致。暂停和清队是两个不同动作，撤销后的一切旧回调都必须经过代次检查。

Java 控制下，主识别定稿与停顿后的短识别对数字有分歧时，内部的 `asr.final` 可带 `measurement_conflict=true`。该字段只在当前识别窗口的有效定稿上使用。Java 保留原文字，撤销可能冲突的草稿，再由回答策略判断是否请求重述。语音推理服务仍只返回 `text`。兼容入口传入同名字段也不会改变 Java 的回答决定。

仅在绑定隔离探针、预合成开启且存在预调用时，Java 控制器内部可发布 `draft.audio` 观测。包含回答 `id`、固定枚举 `reason` 和相对起草时刻的 `timing`。它不授权播音，不是 Python 推理服务的必需消息，不改变旧 WebSocket 握手。字段和读数见[时延说明](verification/README.md)。

## 统一网关工作流

| Java 请求 | 网关的固定上游行为 |
|---|---|
| `GET /v1/voice/mjsip.atd?sr=16000`，升级为 WebSocket | 保留 `/v1/atd/session?sr=16000` 的二进制音频和 `playing` 顺序。必须先收到 `atd-detector/1` 的 ready，随后以 320 毫秒采样时钟校验 tick。旧的业务事件流不能提供这个契约 |
| `POST /v1/voice/mjsip.asr` 和 `/v1/voice/mjsip.short-asr` | 原始 PCM16LE，16 kHz 单声道。长度为 640 字节的正整数倍，保留 Content-Length。只有服务端指定模型，不接受目标地址 |
| `POST /v1/voice/mjsip.tts` | JSON 中仅有 text、lang、speed，返回裸 PCM16LE。以上声音端点可用同路径附加 `/health` 核对协议，健康检查不生成文字 |
| `POST /v1/chat/completions` | 日常 `mjsip.reply` 可在停机时切换 Luna 与 Mini，固定评测 `eval.atd.answer` 只用 Mini。两者仅传文字，启用流式用量、关闭存储并固定为无额外推理。临时对照使用独立工作流。按真实供应商编码，传 `X-Gateway-Expected-Provider` 和 `X-Gateway-Expected-Model`。先校验回执中的工作流、供应商、实际型号及正整数版本，再接收 SSE。模型事件带型号时必须匹配计价快照 |

每次请求使用本次解析的不可变绑定。无关工作流的全局版本变化不改变当前通话的模型身份。身份不符、重定向或中途断流均不得重发。取消要同时终止读取并归还上游容量。费用不能确认时保留预占。语音项目的音频路径仅允许固定的本机服务。

## 兼容模式的通道与编码

下文从本节到文末仅适用于 `legacy` 双 WebSocket 部署，包含旧评测适配器的授权和用量协议。

Java 每通分别建立两条本机 WebSocket。两条都按序发送每帧 **640 字节、16 kHz、单声道、小端有符号 PCM16** 的二进制消息。每个二进制消息对应 20 毫秒语音，无 WAV 文件头。控制和回传消息采用 JSON 对象。Java 不接受服务端直接推送的二进制消息。

| 连接 | 默认地址 | Java 发送 | Java 接收 |
|---|---|---|---|
| 判轮 | `ws://127.0.0.1:9300/v1/atd/session?sr=16000` | PCM、播放状态 | `tick`、错误 |
| 语音服务 | `ws://127.0.0.1:9372/speech` | `open`、PCM、识别与回答控制、合成请求 | 识别结果、候选命中信息、获准分句、Base64 音频、用量与错误 |

判轮通道打开后，Java 标记检测器已连接，也能识别 `ready` 和首个 `tick`。语音端必须完成 `open/ready` 协商。两端均已就绪，后端才进入 `READY`。检测器已连接仍可能尚无有效首拍。

## 判轮通道

Java 允许送出回答时发送 `{"type":"playing","value":true}`。该答退出时发送 `false`。检测器从尚未完成的音频块起应用这个状态，帮助区别播放中的附和与主动抢话。该信号不是接听端的收听回执。

以下为字段示意，只列出本段说明需要的字段。所有位置均相对本通输入音频起点，以毫秒表示。

```json
{
  "type": "tick",
  "k": 4,
  "end_ms": 1600,
  "raw": "turn_end",
  "agg": "turn_end",
  "token": "turn_end",
  "p_eot": 0.74,
  "p_speak": 0.08,
  "events": [{"type": "turn_end", "trigger": "model"}]
}
```

- `k` 从 0 起，`end_ms = (k + 1) × 320`。Java 以 `end_ms` 校验相邻拍连续性。缺拍、重复或倒序都不能用上一次判断补齐。
- `raw` 是原始标签，`agg` 是聚合后标签，`token` 是解码结果。`p_eot` 汇总预判和正式结束的概率，`p_speak` 汇总用户发声相关标签的概率。`ms` 可表示该拍推理耗时，不属于采样时间轴。
- `events` 可含 `turn_start`、`eager`、`resumed`、`turn_end` 和 `context_reset`。`start_ms` 描述开口位置。话轮何时允许提交见[判轮与句末确认](architecture/turns.md)。

## 语音通道握手

`/speech` 仅允许来自 `127.0.0.1` 且不带 `Origin` 的客户端，浏览器不能直接接入。来源不符返回 HTTP 403，模型席位忙约 450 毫秒后仍无法获取则返回 503。服务端限制收到的单条消息不超过 131,072 字节。

`open` 必须先于语音通道的音频。后端对首条消息设 4 秒等待，检查本机来源、指令长度、预算及可选的模型绑定。回传 `ready` 时携带 `draft_tts` 协商结果。接收方没有协商预合成时，普通文字预调用仍可使用。

| 字段 | 类型 | 语义 |
|---|---|---|
| `instruction`、`usd_limit` | 字符串、数值 | 业务指令不超过 24,000 个字符。单通限额须大于零且在本机服务允许范围内 |
| `model_pin`、`java_pid` | 字符串、整数 | 可选绑定摘要用于识别配置变化。进程号用于本机资源观测。均不传模型密钥 |
| `prefetch`、`draft_tts` | 布尔 | 是否允许文字预调用、是否允许本地首句预合成 |
| `fast_start`、`low_latency` | 布尔 | 快速起草和低延迟协商。后者还检查前者及预调用是否允许 |
| `short_asr`、`measure_inflight` | 布尔 | 是否附带允许的短段转写、是否上报识别中的状态信息 |
| `refresh_followup`、`retain_followup`、`recheck_warm` | 布尔 | 是否允许追问窗口刷新、保留及复查预连接。依赖关系见[配置表](deployment/configuration.md) |
| `short_followup`、`recover_tts` | 布尔 | 普通中文短首句提示，以及允许合成失败按单轮报告 |

## 识别消息

除握手外，语音控制命令携带正整数 `id`。同通内窗口号严格递增。消息到达的先后不等于新旧关系，Java 会检查窗口和修订号。

| 方向 | 消息 | 必须对齐的内容 |
|---|---|---|
| Java → 语音 | `asr.open` | `id`、`from`、`overlap`，可选 `weak`。起点非负、按 20 毫秒对齐且不可晚于已经收到的音频 |
| Java → 语音 | `asr.refresh` | `id`、`through`。请求窗口内的部分转写，终点在已收到的音频范围内 |
| Java → 语音 | `asr.finalize` | `id`、`through`。同一个结束位置只请求一次定稿 |
| Java → 语音 | `asr.resume` | `id`。解除上一次结束请求，保留同一发言窗口 |
| 语音 → Java | `asr.hint` | `id`、`through`、`intent`，可带短文本。用于识别请求、附和、回声或旁话 |
| 语音 → Java | `asr.partial`、`asr.final` | `id`、`revision`、`through`、`text`、`intent`，可带 `timing`。定稿终点必须与当前请求完全一致 |
| 语音 → Java | `asr.progress`、`asr.cached`、`asr.decoding` | 提供推理状态。是否复用由有效 PCM 决定，不能用这些观测事件代替文字确认 |

`through` 需为按 20 毫秒对齐的整数，且 `from ≤ through ≤ 已收音频位置`。单次识别跨度超过 90 秒会被拒绝。现有语音端按连接保留累计输入，约 600 秒音频后触发长度保护。识别窗口更新不会重置这个累计量。长通话不能按无限时长配置。

例如 Java 发出 `{"type":"asr.finalize","id":7,"through":1600}`，用户随即继续说话，Java 发送 `asr.resume` 并撤掉旧终点。此时即使返回 `id=7`、修订号更大的定稿，只要它仍对应旧终点，也不能触发回答。

## 回答授权

```json
{
  "type": "speech.reply.prepare",
  "id": 7,
  "generation": 3,
  "context_version": 4,
  "at_ms": 1600,
  "text": "这个位置能自己选吗？",
  "history": [{"role": "user", "content": "请解释图里的消失点。"}],
  "transition": "follow_up",
  "constraints": {
    "fields": {},
    "booking": false,
    "words": 0,
    "recall": false,
    "pending": [],
    "withdrawn": false,
    "pickup": false,
    "correction": ""
  },
  "focus_after_audio": true,
  "reply_head": true
}
```

示例是收到实质语音后发生的普通追问。两个可选标志只在 Java 侧条件命中并开启对应参数时发送。`at_ms` 是请求发出时的本通音频位置，`context_version` 属于对话历史，`revision` 属于识别文字，三者用途不同。

| 消息 | 谁发出 | 授予或撤销什么 |
|---|---|---|
| `speech.reply.prepare` | Java | 允许提前生成文字。不得向 Java 输出可播放的回答 |
| `speech.draft.cancel` | Java | 撤销未授权的草稿及其私有音频。同一窗口仍可用定稿正式起答 |
| `speech.reply.commit` | Java | 请求授权匹配的草稿。服务端再次核对任务标识、正文、上下文与约束 |
| `speech.reply.start` | Java | 不依赖旧草稿，直接用定稿创建已授权回答 |
| `speech.reply.cancel` | Java | 停止当前回答和相关合成，释放私有候选 |
| `draft.first`、`draft.failed`、`draft.reuse`、`draft.miss` | 语音服务 | 通报草稿首字、失败、复用或未命中。不能直接驱动播放 |
| `reply.first`、`reply.segment`、`reply.done` | 语音服务 | 首个增量、已批准分句和文字完成。空白分句不会申请合成。`done` 不代表所有音频都已播放 |
| `tts.start` | Java | 携带 `id` 与已获准的 `text`。同一回答只能有一个尚未返回的合成请求 |
| `tts.pcm` | 语音服务 | 携带匹配的 `id`、`text` 和 Base64 字段 `pcm`。内容为 24 kHz 单声道 PCM16，可带 `draft_audio`、`timing` |
| `tts.failed` | 语音服务 | 已协商单轮恢复时报告匹配的失败分句。Java 先核对归属，再撤销本轮 |
| `usage`、`resource`、`error` | 语音服务 | 用量、资源观测或连接级异常。用量与文本是否送达分开计算 |

`transition` 的在线取值为 `normal`、`follow_up`、`switch`、`correction`、`cancel` 或 `resume`。独立叫停由 Java 进入等待状态，不把 `pause` 当作外部生成指令。`history` 只含 `user` 与 `assistant` 消息。用户话语不会被提升为系统指令。

## 消息顺序与异常

1. 两个 WebSocket 各自按入队次序发送。每条连接独立限制未发消息和发送时间，不能假定两个端点按同一先后返回。
2. 旧回答的消息按 `id` 和 Java 本地代次拦截。当前回答中分句顺序不符、重复结束、奇数字节 PCM、无匹配分句的合成回包属于协议异常。
3. 即使 `finish=stop` 或缺少 `finish`，整轮没有获准分句仍记为不可回答。`finish=length` 标记生成受限。已有分句又标 `empty` 则前后矛盾。这一规则适用于 Java 已经收到 `reply.done` 的情形。语音服务先报 `error` 的异常断流属于连接故障。
4. 识别、生成和合成分别有自己的撤销条件。语音通道断开后不能只换一条连接继续使用旧的窗口编号和队列。详见[故障隔离](verification/README.md)。

### 实现定位

Java 扩展包 `com.remond.speechgateway.provider.atd` 中，`AtdSocket` 处理串行写和 JSON 接收，`AtdSpeechCall` 处理消息分发，`AtdTurns` 判定窗口和终点，`SynthesisQueue` 核对分句。Fish 的 `realtime/atd_server/server.py` 负责判轮流，`local_mac/cascade/service.py` 负责语音连接，`recognizer.py`、`replies.py`、`flash.py` 分别实现识别、分句与外部文字适配。
