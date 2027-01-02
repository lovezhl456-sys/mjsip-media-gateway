# Java 控制模式的组件与数据边界

[架构总览](README.md) · [电话生命周期](turns.md) · [部署与回退](../deployment/java-control.md) · [协议对照](../atd-cascade.md)

**一通电话只有 Java 可以提交回答、决定播音和撤销旧答。** Fish ATD 给出逐拍标签。两种识别器把指定窗口转成文字。本机或外部文字模型提供候选回答。Kokoro 合成指定分句。Java 将这些结果与本通实际发出的音频回执对齐。

## 组件怎样组合

```mermaid
flowchart TB
    phoneSession["AtdSpeechCall<br/>通话队列、播放代次、回执"]
    turns["AtdTurns + AsrEndpoint + DetectorEvents<br/>判轮、续说和打断"]
    ctl["JavaSpeechController<br/>单通语音控制"]
    win["RecognitionWindow<br/>识别窗口、刷新与修订"]
    replies["ReplyController + ReplyAudio<br/>起草、授权、撤回与私有首段"]
    policy["ReplyPolicy<br/>提示、约束、分句与语速"]
    bill["MeteredModel<br/>预占、调用、取消和清算"]
    store["VoiceStore<br/>MySQL"]
    llm["LanguageModel<br/>独立 Maven 组件 voice-llm"]
    device["InferenceScheduler<br/>主设备与短段 CPU"]
    acoustics["AcousticInference<br/>本机 HTTP"]
    phoneSession --> turns
    phoneSession -->|VoiceChannel| ctl
    ctl --> win
    ctl --> replies
    replies --> policy
    replies --> bill
    bill --> store
    bill --> llm
    win --> device
    replies --> device
    device --> acoustics
    unified["可选统一模型网关<br/>固定工作流与真实型号"]
    acoustics -.-> unified
    phoneSession -.->|判轮长连接| unified
    llm -.-> unified
```

`AtdComponents` 是装配入口。每通注入一个 `VoiceStore`、一个 `AcousticInference` 和创建 `LanguageModel` 的工厂。业务决策在本通的串行队列中完成。网络、数据库和设备推理在其他线程执行。回调先回到本通队列，再核对识别窗口、播放代次和上下文版本。

| 需要替换的能力 | 接口和实现 | 变更范围 |
|---|---|---|
| 文字模型 | `components/llm` 中的 `LanguageModel`、`ChatCompletionsModel` 和 `ChatStream` | 相同协议改连接配置。新协议增加实现及装配，单独验证流式事件、取消、异常和用量 |
| 本机声音模型 | `AcousticInference`、`LoopbackInference` | 语音格式、端点与适配器。无需改 SIP、判轮、账本或文字服务 |
| 识别与合成调度 | `InferenceScheduler` | 保持在途上限、短段隔离和撤销语义，设备真正空闲后才执行后续算子 |
| 对话和发音规则 | `AtdDialogue`、`TaskState`、`ReplyPolicy` | 变更提示、业务约束和授权。模型没有预约、支付等执行权限 |
| 预算与用量 | `VoiceStore`、`MysqlVoiceStore` | 事务和清算规则独立于模型协议。接口中没有电话音频和对话正文 |

`voice-llm` 可单独打包。它不依赖网关、Fish、JDBC 或通话对象。流式接口接收消息，返回增量、完成原因和可选用量，支持发送前准备、总超时和取消。电话端只通过接口获取结果。运行时与中控在同一个 JVM 内，无需另建文字代理进程。

启用[本机模型网关](../deployment/java-control.md#统一模型入口)时，`LoopbackInference` 只换声音工作流地址。判轮握手、序号校验、识别窗口、话轮事件和播放授权都留在 Java。`GatewayBinding` 负责文字工作流、实际型号和供应商回执，模型仍按专库快照结算。日常和固定评测通过不同的工作流发出 GPT 请求。连接断开即撤回相关任务，不能把本机音频改投其他地址。

在可选的本机提前起草模式下，语音末尾短暂停顿即可用最近一个完整的普通问句生成私有候选。与此同时继续核对识别窗口。每个窗口至多一次起草，未采用的草稿和预合成不能进入播放或历史。受保护的业务、弱音、未完句和有精确字段的改口不走这一优化。独立的首问准备要求两份覆盖不同的稳定识别。选用外部模型时仍需原有业务授权、费用检查和正式的分句批准。

[可选 TEN Q4](../deployment/ten-turn.md) 使用文字组件的专用回环协议。`TenEvidence` 每通独立，在途请求和待处理最新稿各最多一个。推理线程只提交结果，通话循环核对时钟与版本。挂断取消任务并关闭专用客户端。

## 音频来源与判轮

[接收时钟](playback.md)给每帧标明原包、纠错、外推或补静音。主识别保持时间连续。补偿帧在判轮、近端起声和来电人声分支使用零值，不能单独触发暂停或进入声纹参考。TinySilero 每 512 个 16 kHz 采样点更新语音概率。WebRTC VAD 每 20 ms 检查一帧 8 kHz 近端信号。观察模式仅记录。均衡模式在增益前由 [VoiceFusion](../../src/main/java/com/remond/speechgateway/provider/atd/audio/VoiceFusion.java) 结合 WebRTC 活动、TinySilero 概率、幅度和过零率估计噪声底。两路支持时允许低声进入连续起声判定，低概率的宽谱噪声被排除，确认人声的短尾保留三帧。起声仍需连贯三帧。缺少任一路时回到原能量条件。模型的阳性计数不等于话轮数。

[AcousticProcessor](../../src/main/java/com/remond/speechgateway/media/dsp/AcousticProcessor.java) 的 SpeexDSP 回声滤波器使用本腿发送回执后的参考。既有投影已处理时保留该结果，否则须满足能量下降与相关条件才采用自适应结果。AGC2 以 10 ms 为步长处理主识别副本，增益上限默认 12 dB，设为 0 可独立关闭增益。释放通话时销毁状态。依赖缺失保留原有近端路径。

## 识别与判轮并行

**定稿和接话分开决定。** 检测器没有确认接话时，识别仍可听完整段。已有答复尚在等待或播报时，真实问题、明确改口、叫停沿用已有意图判断。语义不明的陈述须等到定稿，再核对是否有超过一秒的有效发声，或主识别和短识别是否共同覆盖并确认了末句。静音和相同音频位置的重复通知不会累加发声。只有短声且接话依据不足时记录 `asr_no_takeover`，保留原答。若原答在复核期间自然结束，也不会自动把短声变成新问题。

`DetectorProgress` 只决定检测器提供的证据是否仍然有效。协议未就绪或运行中落后超过 1280 毫秒时，本通交给独立识别。若已握手但首拍还未到，允许追赶至输入音频的第 3.2 秒，期间旧拍只作校验。落后不超过 640 毫秒后才恢复使用这一通的检测结果。两条路径一直共用同一份话轮状态，识别不为追赶额外等待。

`TurnMode` 按通选择。`asr` 不建检测连接，`dual` 并行接收两路证据，`required` 继续要求有效的 ATD。`AtdSpeechCall` 只在本通的单线程事件循环推进。没有检测器时，起声、续说、附和、叫停、追问、定稿和下一轮都由近端和识别证据驱动。

```mermaid
flowchart LR
    A["近端音频，每帧 20 毫秒"] --> V["近端人声与实际静音"]
    A --> T["主识别与短窗修订"]
    A -.可选.-> D["ATD 标签与帧序"]
    V --> S["AsrEndpoint 判断"]
    T --> S
    S --> E["AtdTurns 请求一次定稿"]
    D --> E
    E --> F{"同一轮、当前终点、无续说？"}
    F -->|是| B["保护附和与旁话，核对任务再提交"]
    F -->|否| C["作废旧稿并继续听"]
```

对于完整的低风险问句，主识别有两份覆盖不同且逐字相同的转写，持续低电平静音满 1280 毫秒时可请求定稿。三份一致且覆盖位置相隔至少 320 毫秒时，最早可在 1200 毫秒申请。较复杂的完整咨询和讲解请求还要通过当前任务检查，至少等 1440 毫秒。一般片段需 1920 毫秒，弱声或受保护提示需 2560 毫秒，再交由统一的定稿规则判断。必要的续说等待仍然生效。断流不会凭墙上时间补齐静音，定稿前再开口会撤销候选。ATD 先到时沿用原有判断，识别先到时忽略已被覆盖的迟到事件。`asr_end_stable`、`asr_end_safe`、`asr_confirm` 分别标出稳定定稿、保守定稿和结束附加等待。审查响应速度应核对接听端实收的正式正文。

## 一句话如何通过各组件

1. **收音。** Java 把上行归一为 16 kHz、20 毫秒一帧。保留本通有界音频环，检测器可用时并行传给 ATD。ATD 的 320 毫秒标签、概率与播音位由 `DetectorEvents` 转为话轮事件。模型解码重置不等同于挂断。
2. **听清。** Java 按采样位置截取主识别和短段识别窗口，主窗口上限 90 秒，另保留 3.2 秒判轮余量。部分稿在途时只保留最新待刷新位置。定稿与正在识别的音频逐字节相同，可以直接提升优先级。与已完成的窗口相同，可以复用文字。用户续说后，原终点和过期短段提示失效。
3. **准备。** `ConnectionHints` 允许文字客户端仅建立 TCP 或 TLS 连接。此时没有 HTTP 请求体或授权头。起草会实际调用模型，需要先预占费用。对端在请求前关闭空闲连接时，下一次租用尝试识别失效连接。正文可能已经发出后，网络层禁用自动重试和跳转。
4. **批准。** 起草和定稿必须核对窗口、播放代次、历史版本、用户问题、约束和回答规则。已撤销的音频永远不能再播。同一窗口短暂修订后又恢复完全相同的输入时，已完整返回的文字重新审核，声音重新合成。已发出但未完成的同一输入不重复外发。新内容或下一轮可以重新请求。
5. **发声。** Java 从可播放分句队列取出下一段。预合成仅处理当前轮的私有首段，缓存不超过 8 秒。准确匹配获准原文后可直接使用或等待同一项推理。若预合成失败，可在授权后重新做本地合成。外部模型的生成上限不会使已经获准的前半句倒退。
6. **中断。** Java 撤销旧任务并推进播放代次。已经发出的声音无法收回。只有获得完整发送回执的分句写入助手历史。迟到的文字、识别或合成回调不能改写新回答。

## 用户改口和无需外发的回答

`TaskState` 只在正式提交时接受用户明确说出的条件。仅报出日期、时间、人数、座位且能完整匹配的中文短句也能建立预约意向，未明确的选项保留为待核对。改口只更新相应字段。撤回整项预约后清除旧预约历史。启用上下文聚焦时，[撤回一次改动](replies.md#撤回一项修改后哪些条件还有效)只恢复对应偏好，重新预约另起记录。对话意向不能证明交易已办理。明确叫停后留在接听状态。只要同一句还包含后续任务，就不能把整句当成叫停。

`ReplyPolicy` 将格式、上下文、可见字段和用户原话冻结为本轮计划。`LocalReply` 处理符合条件的验证码口述、无需继续的撤回、字段完整的简短核对和座位保证询问。只有整句能由已核实字段还原，才直接复述用户的日期、时刻、人数和座位。附带其他问题或动作时返回常规审核路径。命中时不创建收费文字请求。开启预调用和首段预合成时，可以提前合成本轮的私有音频。正式提交须再次匹配窗口、上下文版本、播放代次和答复全文，撤回后丢弃缓存。新一轮生成前还会过滤命中过敏感数字规则的历史话轮。该规则只覆盖能从识别文字判断的特征，不能替代完整的隐私检测。

```mermaid
flowchart TD
    check["Java 审核本轮意图与约束"] --> route{"是否有可核实的本地答复"}
    route -->|是| fixed["本地固定答复，等待正式提交"]
    route -->|否| model["MySQL 预占 → voice-llm 生成 → 清算"]
    model --> review["按输出格式与交易回执审核分句"]
    fixed --> approve["确认当前窗口与播放代次"]
    review --> approve
    approve --> tts["本机语音合成"]
    tts --> sent["核对实际发帧和完整分句回执"]
    sent --> record["只记已完整发出的助手分句"]
    model -->|请求失败| recover["区分单轮失败和终止条件"]
    tts -->|无有效声音| recover
```

`reply_local` 与 `llm_first` 分别标记 Java 已批准本地答复和文字模型输出。首个非全零发帧回执可以清除连续失败计数。用户是否听清、内容是否切题以及整答是否送完仍须从接听端复核。[故障分级及一次性提示](atd-failures.md)说明建呼拒绝、连续失败和释放边界。

同一句话里，来电人可能放弃前一种做法，又继续问另一种做法。前后都是独立方法问题、中间有明确放弃且不涉及办理或授权时，保留讨论对象和仍适用的条件，向模型说明只答后一个问题。只说停止时没有新的回答要求。在办事项、授权限制和原样复述等特殊要求继续使用原来的处置。判断下一轮能否沿用这个话题时，复用相同的判断条件。原始识别和已听到的分句仍按原顺序留存。

### 提前做的工作如何作废

- [首问和句末](turns.md)由 Java 核对音频覆盖、转写版本和真实结束事件。两个独立开关分别决定是否提前准备，以及是否可在中等置信结束时免去额外一拍。
- [本轮回答计划](replies.md)冻结业务边界。本地处理与模型返回的分句都须满足正式播放条件。私有候选队列满时不打断当前通话。
- [可逆暂停](playback.md)只暂缓投递。确认接话后才撤销旧回答并推进播放代次。误判恢复时继续原队列。

## Python 运行环境与模型

| 路径 | 原兼容链路 | Java 控制模式 |
|---|---|---|
| Fish 的 `local_mac/.venv` | Fish `realtime1-mini-atd`，负责流式判轮 | 不需要这套独立解释器，ATD 权重继续使用 |
| Fish 的 `local_mac/vendor/AmphionLive/mac/.venv` | Qwen3-ASR-0.6B-8bit 主识别、SenseVoiceSmall-int8 短段识别、Kokoro-82M-bf16 合成 | 两个进程共用此环境，分别加载 Fish ATD 和三个语音模型。目录名中的 AmphionLive 不代表还加载了一个对话模型 |
| 兼容工作台的隔离 Python 3.12 环境 | `voice.providers.flash` 获取连接配置、调用外部文字模型，未加载本地大语言模型 | 不参与。外部请求由 `voice-llm` 发起 |

主识别的[短窗解码器](../../inference/asr_decoder.py)只负责组织本次计算。特征提取、预填充、末词推理在设备上按依赖执行，CPU 逐词取得编号，取消仍在词边界生效。请求间不传递音频、词元或解码缓存。主识别与合成继续共用设备调度，短句复听走独立资源，识别结果能否纳入本轮只由 Java 判断。

### 弱声追问怎样复听

- 启用电话插话保护时，[OverlapLevel](../../src/main/java/com/remond/speechgateway/provider/atd/audio/OverlapLevel.java) 只向判轮器提供独立的限幅副本。连续三帧有声才逐步增加增益，上限为五倍。发现强音立即恢复原幅，连续静音一拍后重置。回声判别、近端检测与主识别均不使用这份判轮专用副本。
- [AcousticContinuation](../../src/main/java/com/remond/speechgateway/provider/atd/control/AcousticContinuation.java) 只在同通普通咨询确认让话后复听。上一答须已有实质发声回执，或已提交且仍在等正文。失效任务、已结束的回复、纯附和或没确认交接的声音都不会凭这个条件启动复听。上一问最多 5.5 秒，新问 0.52 至 3.5 秒。通过两段能量和峰值严格筛选后，把上一问和增益受限的当前副本送给同一台本机主识别。只提取清楚分句边界后的当前片段，核对长度、原话重合度、常见否定词的位置和风险条件。指令、精确字段、预约变更和授权问题不靠复听决定。
- 复听只有一次。收到新增有效语音、窗口切换、授权准备或正式定稿时结束。正常送音时，等待超过一个 320 毫秒判轮周期便把主稿交还，迟到结果作废。原始音频不会进入外部文字工作流。若本轮实际调用外部模型，经筛选的弱声候选和原转写一并作为文字发送，供辨别同音字，不能据此清队、替换定稿、改变任务条件或追加一次模型调用。候选不能覆盖后续主稿修订。

Python 保留模型自身需要的流式缓存、特征提取、解码、发音处理与设备互斥。每个新来电都创建独立的判轮状态。预先计算的部分只含数字零，涉及用户开头 240 个采样点的部分必须等来电后再算。声学端点不接收系统提示、历史、价格或密钥。

### 短识别的排队和撤销

同一通电话的短识别由 [InferenceScheduler](../../src/main/java/com/remond/speechgateway/provider/atd/control/InferenceScheduler.java) 在独立的单线程上执行。主稿复核、同音比较和尺寸核实各自登记结果和撤销信号。一个任务已经算完、回调还在通话线程排队时，另一个任务仍可提交，不能让先前的结果或超时通知失效。主动取消只影响对应任务，整通关闭才清除所有未决回调。

复核限时包含排队。词义复核的普通短识别在途时，未答问题的回听仍受 150 毫秒上限约束。过期时交还主稿，不能因等复核丢掉这轮发言。主识别和正式合成继续使用原来的设备调度。

### 同一段来电有两种读法

[WordContrast](../../src/main/java/com/remond/speechgateway/provider/atd/control/WordContrast.java) 只在开启低延迟、预取、上下文聚焦、短句识别和尾音核对时工作。对普通音量的语音，主识别在同一短词上有过改写且进入安静期，可用空闲短识别通道复听同一份音频。每轮最多尝试两次。单次排队和推理共用 180 毫秒预算，正文不等它。继续说话会使之前的结果失效。

两份稿件必须等长、两端一致，分歧在一至三个汉字之内，并与主识别不稳定的位置重合。排除数字、敏感字段、否定、许可及办理请求。普通咨询通过授权检查后，只在本轮用户消息中附上读音线索，保留原转写。它无权改变意图、分配话轮或写入来电历史。起草时固定已经到达的线索，晚到结果不能让同一份草稿多发一次请求。

## SQLite 与 MySQL 各自保存什么

兼容链路可通过旧工作台的 `evaluation.sqlite3` 读取连接、模型定义和钥匙串引用。旧服务的费用文件单独保存。Java 控制模式不加载这套工作台，也不读写该 SQLite 或旧费用文件。语音评测工作台的 MySQL 与电话中控的 `voice_gateway` 是不同的业务库。

| 中控表 | 保存内容 | 不保存 |
|---|---|---|
| `atd_model_profile` | 模型、版本、地址、密钥变量名、费率、预算、已占用金额和开关 | 密钥原文和钥匙串口令 |
| `atd_model_request` | 随机请求与通话编号、版本、费率快照、预占金额、令牌量和结算状态 | 电话号码、录音、逐字稿、系统指令和回答原文 |

```mermaid
stateDiagram-v2
    [*] --> RESERVED : 事务核对版本和额度
    RESERVED --> UNSENT : 确认未外发，释放预占
    RESERVED --> ACTUAL : 收到可信用量
    RESERVED --> UNKNOWN : 可能已发出，用量缺失
    UNKNOWN --> ACTUAL : 对账取得可信用量
    ACTUAL --> [*]
    UNSENT --> [*]
```

未知用量保留整笔预占，不能当作实际花费或零费用。挂断仍会尝试完成清算。数据库不可用时不继续新扣费，异常中止后残留的 `RESERVED` 需要对账。普通配置按配置名累计。两种固定 GPT 配置保留累计列，准入时按北京时间自然日统计已发生和预占金额，最终以网关共享额度为准。`call_limit_usd=0` 表示没有附加单通上限。表中不自动合并其他系统的历史用量。

## 从号码到媒体回执

1. [路由](../../src/main/java/com/remond/speechgateway/routing/SipRoutingProperties.java)启动时验证内置模式或扩展后端。被叫号码只选择已绑定的处理器。[后端装配](../../src/main/java/com/remond/speechgateway/assembly/BackendRouter.java)负责注册与配置，厂商连接资源仍由各自的适配器管理。剧本运行时只接收已启用剧本的号码集合。
2. [会话](../../src/main/java/com/remond/speechgateway/service/SessionManager.java)为一次协商读取一份媒体策略，按会话建立后端。[主链路](../../src/main/java/com/remond/speechgateway/service/GatewaySession.java)在切代锁下交付主音频和 Agent 消息。通过 `CallTrace.Leg` 发送脱敏事件，查询和文件写入归操作台。
3. [旁路](../../src/main/java/com/remond/speechgateway/service/InputObservers.java)仅在有观察者时建立。每通每个观察者独立串行，最多积压 16 帧，满时淘汰最旧语音。外部打断、保持、输入静音取消待发旧音频，内部播放权切换保留连续上行。正在运行的观察回调可以结束，连续切代通知可能合并。关闭时请求合作取消，1 秒后仍未结束就保留同名保护并告警，直到 SDK 真正退出。主后端的音频不得放进这个允许丢帧的队列。
4. [模型事件](../../src/main/java/com/remond/speechgateway/provider/atd/control/event/SpeechEvent.java)区分识别、答复、合成和诊断。先排除失效代次，再解码音频。`AtdSpeechCall` 在原有单通队列里处理授权分句、失败通知和实际发送回执。`AtdObserver` 不推进判轮，`TurnSink` 只承接判轮命令。
5. [策略语言层](../../src/main/java/com/remond/speechgateway/provider/atd/policy/language/Consultation.java)识别询问、改口与撤回。任务和偏好读取同一事实，不回调对话状态。`G711` 与窄带解码器在 `media.engine`，协议和音频格式保持不变。

关闭顺序、等待和隔离的可执行样本见 [SessionLifecycleTest](../../src/test/java/com/remond/speechgateway/service/SessionLifecycleTest.java) 和 [InputObserversTest](../../src/test/java/com/remond/speechgateway/service/InputObserversTest.java)。
