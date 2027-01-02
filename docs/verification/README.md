# 运行状态、时延和故障边界

[回环与插件验证](../guides/quickstart.md)从隔离号码复现两段音频和打断。[回退轨迹](../operations.md#错误与回退证据)区分媒体名额归还、故障隔离与会话最终释放。

[合并与日常发布检查](quality.md)列出构建配置、必测入口、合成夹具和验收记录。

[转接与信令](../operations.md)逐条区分尝试、协议应答、媒体双向发送、主叫恢复和恢复后首段声音。没有媒体的尝试保留其 SIP 响应。页面提示丢失事件或存储异常时，不据此断言某次动作没有发生。

[单通诊断](../diagnostics.md)从日常 9989 席位和已核验的合成录音读取证据。在「运行状态」核对本次启动的发布标识、实际开关、承接语、组件与上次自检。历史电话的模型取自该通记录。只有账本时不能由当前配置补出历史版本或接听结果。诊断库故障不应触发重新拨号。

[媒体质量](../operations.md#阅读音频质量)使用在通数据或结束时的逐腿快照。`audio_quality` 记录本端队列、补偿、远端回授与编码前样本，`acoustic_quality` 记录有效声学块、降噪以外的前端处理和回退。详见[媒体回归](#媒体回归)。

[技术文档](../README.md) · [架构图](../architecture/README.md) · [接口协议](../atd-cascade.md) · [部署参数](../deployment/configuration.md)

**网关能接电话、模型能接收请求、音频已发出和用户听到回答是四种不同状态。** 定位问题时，先查缺少哪一个状态，再沿它前面的组件查原因。

## 剧本分机

[9988 试拨与验收](../playbooks.md)沿用准入策略。接通后核对版本、收号、查询编号、分支和完整提示。网页或电话的播报中断都不能视为确认已发完。转接区分排队、拒接、桥接和坐席退出。写入超时不得当作取消，先看业务回执。摘要失败看投递次数，不能重做业务请求。回退后既有电话保持原版本。

## 网页语音测试

[完整步骤](../deployment/voice-test.md)覆盖 9989 本机拨测、挂断和无声排查。`sip_invite` 的 `transport=voice_test_ws` 标识网页接入。`ws_first_rtp` 为首个上行包，`ws_rendered` 是浏览器回报播放位置，`ws_cleared` 表示旧缓冲已清理，`ws_media` 汇总两向包数、跳帧与过期。只有实际提交给音频线程的帧能产生渲染进度，网络静音也会计入包数。回执不会触发模型再次播放。核对延迟时分开记录接通、首包、返听、正式正文和打断后的旧答残音。

## 复核来电人声与插话

在全链路时序中对照 `vad_start`、`vad_end` 的音频位置与确认时刻，标记延迟保存在 `lagMs`。旧记录或未闭合区间不补造时长。用 `early_command` 和 `playback_paused` 核对先停播，再看 `playback_resumed` 或清队与最终接话。声纹相似、不同、未知和受话人意见分别记录，不能单凭标签断言接听端已停止旧声。[本机开关与独立预检](../deployment/caller-evidence.md)。

## 复核 TEN 判轮

[配置与离线复测](../deployment/ten-turn.md)。先核对策略记录 `tenShadow` 或 `tenGuard`。跟踪同一轮的 `ten_request` 与 `ten_finished`、`ten_unfinished` 或 `ten_wait`，分别对照媒体位置和事件到达时间。观察模式只出现 `ten_shadow_hold` 建议。保护模式的 `ten_hold` 后核对 `ten_resumed` 或 `ten_release`，同时查续说是否保留以及是否重复提交。

`ten_pending`、`ten_no_match`、`ten_late`、`ten_unavailable` 表示结果未到、稿件不匹配、超时或不可用。新起声或改稿撤销的请求可能没有返回事件。逐通比较末声至提交、首段正文实收以及抢答次数，不能把标签命中数直接算成拦截次数。

## 电话端的等待和停声

在隔离电话用 `MJSIP_FRAME_TIMING=on` 记录事件时，应按通话、回答编号和同一接收时钟匹配。分别对齐末次近端语音、`COMMIT`、第一段正式合成、实际收到的过渡短语和正式语音。用同一音频、同一文字到达计划和相同合成条件开关对照，量化 Java 可以改变的等待。真实模型另核对通话结果，避免把上游波动算成工程收益。

把首个可听提示、首个正式音频和首次听到切题内容分列。若用户插话时只听到了礼貌用语、题干或没有可用信息的半句，保留播放记录和打断事实，切题回答仍需标为未收到。两侧旧声都确实覆盖插话起点才可比较停声速度，不能用段间停顿当作成功让话。双轨实收以隔离拨号端为准，日常无录音时保留缺证标识。

| 事件 | 解释与边界 |
|---|---|
| `EOT`、`DYNAMIC`、`DYNAMIC_LOW` | 结束判断和两种动态提交。以相同音频的提交时刻核对收益，同时检查续说、改口和弱尾音 |
| `PAUSE_VOICE`、`PAUSE_WORDS`、`PAUSE_OK`、`RESUME_OK` | 触发暂停的判轮信号或识别文字、暂停与恢复。对照 `SHORT_TEXT`、`PART_TEXT`、`SPEECH_VOTE` 和 `TAKE_VOTE` 判断先后，实际让话看 `FLOOR_TAKEN` |
| `PREVIEW`、`TRIM` | 首段复用状态与跳过的近零毫秒数。复用只说明取得了音频，仍须核对正文授权、首字和部分识别排队 |
| `ACK_QUERY`、`ACK_SKIP` | 安排等待或因正文进度取消。安排过定时器不代表模型已推理或电话有声 |
| `ACK_BEGIN`、`ACK_SENT`、`ACK_CUT`、`ACK_END` | 承接语开始排队、首个发帧回执、用户插话撤回及在途帧结清。首帧可能只有前导静音，结束回执也可能来自用户打断后的收尾。两者均不能证明正式回答成功 |
| `REPLY_SENT`、`first_content` | 正式答复的首帧回执和内容估计。对照接听端实际波形与录音判断听到了什么。区分正文缺失、主动打断、窗口截止和纯提示 |

同一通中的旧声音可能属于提示，也可能属于正文。对照 `ACK_SENT`、`ACK_END` 和 `REPLY_SENT` 标明插话位置。只在两版开口时均有旧声的样本上配对计算停声。按旧答最后有声样本减去来电人开口时刻，另查暂停后是否回流。附和应继续原答，真正插话再核对新问题的回答。相隔很近的短语和正文用发帧顺序拆开，不用静音间隙猜测。

## 容量和就绪信号

| 接口 | 关键字段 | 能说明什么 |
|---|---|---|
| Java `/healthz` | `status`、`components.mediaCore`、`udpTransport`、`sipUdp`、`readyMediaShards` | 媒体、UDP、SIP 和会话管理是否可用。异常时可返回 503 |
| Java `/healthz` | `components.acceptingNewCalls`、`availableMediaSlots` | 还能否接受通用来电，媒体还有多少余量。满载可以保持 HTTP 200 |
| 直连 `/direct/status` | 允许的路由、坐席能力和容量 | 仅在 `gateway.direct.enabled=true` 时开放。纯 SIP 入口不依赖该接口。可查看当前浏览器能否使用相应分机。仍需独立确认实际模型席位 |
| ATD `/health` | `ok`、`tick_ms`、`text_bits`、`sessions`、`draining`、`max_sessions` | 会话槽是否被占用。`draining=true` 表示网络已关闭、推理尚未归还席位 |
| 日常识别独立运行 | `asrOnly`、`asr_only`、`asr_end_safe`、`asr_end_stable` | 不应有检测连接。核对末声音频位置、定稿、唯一正式提交、实收正文与后续问答。重叠时短声定稿不应直接产生第二次请求，检查 `asr_no_takeover` 和原答是否继续。若使用双路且本通检测器失效，另查 `asr_fallback` 与原因 |
| 双路判轮 | `dualTurn`、`dual_turn`、`first_tick`、`asr_confirm` | 装配策略与实际输入分开核对。`detector_ready` 表示协议确认，`detector_warming` 表示首拍仍在追赶，`detector_current` 表示已追至可用范围。标签持续到达时识别也可先判停，若切为独立识别，应在后续健康通话重新看到首拍 |
| Java 模式判轮 `/health` | `protocol`、`ok`、`preparing`、`sessions`、`draining` | 核对 `atd-detector/1`、零输入预滚完成和单席归还状态 |
| Java 模式语音 `/health` | `protocol`、`asr`、`short_asr`、`tts`、`input_hz`、`output_hz`、`asr_decode` | `standard` 为标准调度，`deferred` 为短窗合并提交。旧包可能缺少此项。只表示本机推理端。文字模型、密钥绑定和费用账户由 Java 另行检查 |
| 兼容语音服务 `/health` | `ok`、`busy`、`model`、`thinking`、`preconnect` | 识别、文字与合成所在服务是否就绪、占用以及是否支持预连接。不能证明某一通实际复用了连接 |
| Java `/actuator/health/readiness` 与 `/actuator/prometheus` | 就绪状态和进程指标 | 网关运营状态与媒体计时。不能替代接听端真实播放状态 |

Java 模式进入 `READY` 前还要读 MySQL、核对授权绑定并检查最低额度。每次文字请求再按实际输入上界和最大输出量原子预占。排查收到上游错误后的重复计量时，按本通内部编号和请求编号核对 `atd_model_request`，区分实际、保守预占和确认未发。不要把进程健康、预连接成功和已经获得回答混为一项。

启用[统一入口](../deployment/configuration.md#可选的统一模型入口)后，先核对 `/v1/models` 中的绑定，再查所选模式需要的推理协议和真实 SIP 双向回环。工作流已登记无法证明模型已加载。开启 9989 单席时，已占用的新呼入收到 486，自检未放行、暂停接听或许可失效的新呼入收到 503。检查接听状态要同时看专用许可、会话、判轮席位和进程存活。

## 一轮回答的时间怎样拆

隔离探针用实发用户音轨最后有效样本为起点。最终采纳的草稿以 `draft` 计时，未复用则从正式提交计。撤回、失效和无声分别统计。另报加入 `http_at_us` 后的交付客户端时刻。接听端按下行 RTP 中已经放行的新回答首个有效样本计时，不把旧答尾音、提示、提交或合成首包算成新回答。仅测数字回环时，终端扬声器与声学传播仍在范围之外。

测试事件 `tail_refresh` 标记仅请求补充识别，`tail_check` 记录复核位置，`local_question` 表示本机提前起草。这些事件均无播放权限。必须同时检查下一次续说的撤回、被采纳草稿的真实身份与接听端音轨。SIP 建呼、未送完输入、缺上行或无新声均单列保留。

`ATD_TIMING` 中的 `reused` 表示本进程到下一跳的连接复用。`upstream_reused` 单独来自模型网关的出站连接观测。字段缺失表示未知。两段均需观察，不能从一次本机预连接推断供应商连接已热。

下列名称分属 Java 会话事件、语音服务统计和媒体计时。它们不是全部默认开启的 HTTP 指标。时间轴只在**同一通话、同一窗口、同一回答和同一时钟**内相减。若草稿被复用，文字请求可能早于正式提交。

| 观察区间 | 关键事件 | 主要影响因素 |
|---|---|---|
| 用户开口 → 旧答退出 | `near_candidate`、`playback_paused`、`floor_requested`、`queue_cleared` | 近端检测、短段识别与判轮证据。暂停后可能出现 `playback_resumed`，清队也无法撤回已离开网关的包 |
| 用户末声 → 句末确认 | `eager`、`turn_end`、`eot_hold`、`eot_release`、`asr_final` | 实际送入的音频是否连续、句末概率、识别覆盖位置、文字是否仍在修订 |
| 有效文字请求 → 首个文字增量 | `queued_ms`、`connected_ms`、`sent_ms`、`first_ms` | 这四项均相对同一请求起点。`sent_ms` 看发送前等待，`first_ms − sent_ms` 仍包含传输和服务端等待 |
| 首字 → 首个获准分句 | `draft_first` 或 `llm_first`、`first_clause` | 模型出字节奏、自然标点、任务与格式要求、审核和草稿能否复用 |
| 分句批准 → 收到音频 | `tts_request`、`draft_audio_hit/join/miss/fallback`、`tts_audio` | 合成排队、分句长度、首段预合成命中、有效 PCM 是否可用 |
| 音频入队 → 发出实质内容 | `release`、`first_sent`、`first_content`、`sentence_sent` | 让话保护、前导静音、媒体调度、发送回执。首个完整分句可能明显晚于首次发声 |

### 如何区分句末、合成和让话等待

只在专用回环探针中采集以下信号。`through` 是证据覆盖的音频位置，`position` 是 Java 当前处理到的位置。单调时钟用于同一主机的阶段差值，双轨 RTP 用于判断实际听见什么。不要把二者直接相减。

| 观测 | 如何读取 |
|---|---|
| `end_voice_pending`、`end_voice_released`、`end_voice_resumed`、`end_voice_timeout` | 定稿遇到极短的新声，依次区分进入待核、消退、确认续说、未继续收到帧。终点撤销以后不得再用旧定稿放音 |
| `measurement_conflict` | 疑似被漏掉的尺寸尾数。复核产生澄清信号，不把任一路识别替换成想当然的数字 |
| `paired_question` | 上一轮刚提交时的条件追问已由持续语音、判轮信号及双路转写交叉确认。另核对清队、定稿和新答实收 |
| `asr_superseded`、`local_draft_reuse` | 前者表示用户续说，排队中的旧停顿复核已撤回。后者仅表示同一份本地回答计划在正式提交时仍适用，不计为模型请求或模型回执 |
| `first_check`、`first_ready` 和 `last_voice` | 区分增量复核、提前准备和末次有效语音。用 `turn_end` 到 `commit_draft` 或 `commit_final` 的差值计提交等待 |
| `eot_low`、`eot_unstable`、`eot_guarded`、`eot_measured` | 分别标记低置信、稳定性不足、保护条件阻止、使用稳定证据确认。是否真正省去等待再看 `eot_release` |
| `asr_first`、`responsive_asr`、`responsive_atd` | 首个非空主转写、触发暂停的文字或判轮信号。`asr_partial` 可能只有空结果 |
| `playback_paused`、`playback_resumed`、`floor_taken`、`queue_cleared` | 分开计算暂停、恢复、正式接话与撤回。实际停旧声按接听端旧答末声减去插话首声，只比较双方确实重叠的输入 |
| `draft_audio_no_clause`、`draft_audio_queued`、`draft_audio_running`、`draft_audio_ready` | 未得到可用候选、尚未执行、已在合成、已有音频。候选为空可能源于保护策略，不能推断为模型空答 |
| `draft_audio_text_changed`、`draft_audio_unauthorized`、`draft_audio_failed`、`draft_audio_cancelled` | 分句不同、回答身份或计划变更、私有合成失败、候选已撤回。正式放音仍核对 `release` 和接听端实收 |

诊断行只允许固定原因和整数微秒字段。`queued_at_us`、`started_at_us`、`finished_at_us` 是申请、开始和完成预合成的时间。`final_at_us` 表示模型结束，`authorized_at_us` 表示接受当前回答任务，`decision_at_us` 表示首段正式请求或提前作废。全部相对于同一候选建立时刻。没有发生的步骤不填。排队中或合成中被正式接管时，完成时刻可能晚于决策时刻。普通运行不记录原话、回答或凭据。

本地回答和文字模型调用单独计数。只有真实模型调用才统计发起请求与费用。本地命中的候选以 `local_draft_reuse`、已授权文本和实收首帧分别核对。统一比较时可以报告采用的准备时间，同时列出按正式提交计的保守值，不能把没有发往模型的请求填成零。附和或旁话测试以继续原答为预期，旧的双轮拨号程序记录“没有追问回答”是预期行为，仍要另外确认没有清队、没有额外提交。

### 复核改口与撤回

核对同一轮的原话、正式提交、当前有效字段和 `sentence_sent`。原话含“撤销”不能直接推断整笔任务被撤回。一个问题同时改变多项条件时，对照本次提交的上下文版本，确认未撤回的字段仍可使用。退役意向只参与本机复核，日常诊断不额外保存被移除的提示词和上行原音。

确认让话后，核对上一代晚到的文字、预合成和发帧回执未产生新正文、已播历史或重复收费。实际发送过的请求可能仍返回用量，按账本状态独立处理。测试空答时需同时保留当轮失败和同通下一轮恢复的证据。

### 读数的边界

- `reply.done` 表示文字流结束。`response_complete` 表示上游正常停止，`response_limited` 表示达到长度限制。两者都不能证明整轮播完或回答切题。
- `first_content` 过滤独立客套分句，并检查音频幅度。它是实质语音的近似标记。要判断是否答到用户的问题，需要对应文本和语义，不能用该时间代替。
- `sentence_sent` 是网关收到完整分句的末帧发送回执。电话终端还可能有传输、抖动缓冲、解码和扬声器延迟。
- `ATD_PROBE` 以本机单调时钟记录事件、所属编号和音频位置。`ATD_TIMING` 单列识别与合成的数值计时。部分耗时单位为微秒，采样位置单位为毫秒，进程单调时间戳为纳秒。不得简单相加或跨进程相减。
- 本机电话事件需显式启用受限观测并绑定模型版本。媒体侧 `MEDIA_FRAME` 另有自己的开关。诊断队列也可能丢事件，应先看溢出计数。参见[音频间断定位](../direct-local.md)。

## 单轮异常与整通异常

Java 控制模式按**已提交回答有没有收到非全零 PCM 的发送回执**决定是否清零连续失败次数。完整状态表、错误码、费用和转接边界见 [9989 故障处理与通话释放](../architecture/atd-failures.md)。

| 条件 | 动作 | 原通能否继续发问 |
|---|---|---|
| 空转写、孤立附和、用户要求等待 | 结束窗口或等待。用户主动撤销、插话、外部切代不算服务失败 | 可以 |
| 未提交草稿的临时失败 | 记录 `draft.failed`。若同一问题已经进入发送阶段，提交时不再重复 POST | 可以。只在正式回答失败时计一次 |
| 没有获准分句、只有空白、临时上游异常、缺失结束状态 | `recovery_needed`。移除失败回答，保留用户问题，不写入未发完的助手分句 | 首次可原通重问。HTTP 429、单次 5xx 按此处理 |
| 业务分句合成失败、空 PCM、格式错误被本机推理客户端拒绝、整段全零 | `synthesis_failed`。有旧音频时先撤销该播放代次 | 首次可原通重问。已发出有效声音的本轮不会重复计失败 |
| 18 秒无进展，判轮和通道正常，且没有在途或待播帧 | `recovery_needed`。停止本轮，不自动重发已授权的文字请求 | 首次可原通重问 |
| 连续两个已提交回答都在有效声音发出前失败 | `atd_model_unavailable`，允许跨类型累计，例如先超时再合成静音 | 尝试一次固定提示后结束本通 |
| 已知额度不足、配置停用或漂移、数据库不可用、结算失败、确定的模型鉴权或连接错误 | 建呼时拒接，接通后按 `call.failed` 处理。提示成功、失败、超时或切代均结束旧后端 | 不能靠重问修复。无自动转人工或自动外呼 |
| 迟到的旧窗口、旧修订、旧代次音频和回执 | 按所有者过滤。结算独立完成，不能因撤回而漏记 | 当前有效回答继续 |
| 18 秒无进展仍有在途或待播帧、事件次序矛盾、检测断连或队列失控 | 分别进入 `atd_reply_timeout`、协议、连接或容量保护 | 直接释放，不能保证再送达本地提示 |

**超时按作用范围区分。** Java 模式中 `timeout_ms` 限制文字模型请求。单轮 18 秒巡检检查回答进展，使用独立的单调时钟。故障提示另有 8 秒合成与播放总时限。兼容语音 WebSocket 的 `error` 仍可能触发 `speech_provider_failed` 并结束通话，不能套用 Java 的文字请求恢复规则。

## 关键边界与时钟

| 位置 | 限制 | 超出时的含义 |
|---|---|---|
| WebSocket 连接与发送 | Java 建连超时 4 秒，单次发送超时 2 秒。每条连接待发队列最多 150 条 | 慢连接不能无界排队。Java 合并后的单条文本消息上限为 2,000,000 字符 |
| 后端就绪 | Java 连接中超过 8 秒仍未就绪 | `atd_setup_timeout`。SIP 应答期限单独生效，可能更早拒接 |
| 兼容语音端准入 | 忙时最多短等约 450 毫秒 | 席位仍被占用时返回 HTTP 503。不能借此推断 Java 端口池耗尽 |
| 兼容语音进程输入 | 单次识别窗口不超过 90 秒，同一连接累计约 600 秒音频 | 超限触发语音服务长度保护。多次开窗不会清空累计音频 |
| Java 上行 | 未处理输入超过 75 帧 | `atd_uplink_backlog`。20 毫秒一帧，对应约 1.5 秒音频积压 |
| 检测进度 | 输入音频位置超出最近一拍末端 3,200 毫秒以上 | `atd_stalled`。这是两个音频位置的差。普通墙钟静默不直接等价于检测落后 |
| 回答巡检 | 约每秒投递一次检查，按单调时钟判断 18 秒无进展 | 具体触发还受巡检调度影响。判轮停滞等连接级错误优先 |
| 本地故障提示 | 合成和播放总计 8 秒，每秒巡检。音频至多 6 秒，最多 3 个 20 毫秒帧在途 | 确认末帧才记 `notice_done`。失败、超时、切代立即停止，不补发 |
| 待播 PCM | 新分句加入后超过 1,800 个 20 毫秒帧 | `atd_audio_backlog`。与继续申请下一句的 100 帧水位不同 |

## 常见现象

- **响铃后无法接入 9989**　核对被叫映射、网络入口、`acceptingNewCalls`、启用直连策略时的 ATD 专属容量、`sessions/draining` 和 `busy`。仅端口能连接不足以说明可以开通下一通。
- **旧答忽然停一下又继续**　有 `playback_paused`、`playback_resumed` 而无 `queue_cleared`，通常属于可逆让话。确定已清队却又听到旧声时，区分服务器迟到帧和终端已经缓存的音频。
- **预连接有效但新答仍慢**　若 `sent_ms` 很小，先看首字和分句审核。首段已批准、音频仍未到时再看合成线程与预合成状态。
- **能听到回答但答的是上一问**　检查主识别定稿、旧答是否有实质帧、完整分句回执、`transition` 与任务约束。若主识别已经听错对象，仅调整上下文不能恢复原词。
- **用户静听时声音断续**　分别检查模型是否持续交付分句、Java 是否收到媒体发送回执、是否正在主动让话、下游是否收包。只有双实例的指定内线会补上行静音，单进程电话不能依赖这个机制。

## 故障注入与回环电话验收

`tests/media/atd_fault_loopback.py` 使用真实 Java 网关、私有 MySQL、回环 SIP 和 G.711 RTP。判轮、ASR、TTS 和文字接口使用本机替身。以普通用户在工程根目录运行，准备 JDK 21、Python 3.12、MySQL 8.4 安装目录及构建后的网关 JAR。保持 Python 断言开启。无需模型权重、已有数据库连接或云端密钥。

```bash
: "${JAVA_HOME:?请指定 JDK 21 根目录}"
: "${MYSQL_HOME:?请指定包含 bin/mysqld 和 bin/mysql 的安装根目录}"
export JAVA_HOME MYSQL_HOME
jar_path="${ATD_GATEWAY_JAR:-$PWD/target/mjsip-media-gateway-0.1.0-SNAPSHOT.jar}"
python3.12 -B tests/media/atd_fault_loopback.py --jar "$jar_path"
```

脚本默认覆盖 PCMA 和 PCMU。需要复核指定故障时可用下列命令，`--cases` 还支持 `timeout`、`notice_timeout`、`repeated_timeout` 等长时用例。这些用例会等待真实巡检时限。

```bash
python3.12 -B tests/media/atd_fault_loopback.py \
  --jar "${ATD_GATEWAY_JAR:-$PWD/target/mjsip-media-gateway-0.1.0-SNAPSHOT.jar}" \
  --codecs PCMA PCMU --cases 503_then_silence reset_on_audio interrupt settlement busy healthy
```

| 验收目标 | 观察方式与通过条件 |
|---|---|
| 原通重问 | 空答、空白、缺结束、单次 HTTP 501 或 503、合成异常和超时后，会话编号不变。第一次没有错误声音，第二次收到 1600 Hz 标记，原问题仍在上下文，未播出的回答没有进入助手历史 |
| 连续失败 | 同类或跨类型失败只触发一次提示。验证送入 TTS 的固定中文文本和电话端 2200 Hz 标记，确认 `notice_done` 后收到 BYE。模拟提示合成失败或超时的用例要求不误播且仍收到 BYE |
| 恢复与撤销 | 一次成功发声会清除失败次数。外部打断不应折算成一次失败，旧回答不能泄漏到新代次 |
| 建呼与席位 | 已知额度不足、停用、断库时，收到 SIP 503 且文字 POST 为零。忙线拒接不影响首通。挂断后原会话和测试判轮席位均归还，健康呼叫能再次接通 |
| 费用 | 核对请求次数、预占数、实际用量与未决项。模拟结算故障时保留 `RESERVED`，账户余额和请求明细应一致。收到不完整用量不会自动退款或重发 |

每次运行在新建的私有临时目录初始化专用 MySQL，分配动态回环端口。断库和结算故障只对该临时实例执行。退出时关闭本次网关、模型替身和测试库，核对私有实例后删除临时目录。若无法确认实例已停止，脚本保留目录并报错。每个成功场景输出一行 JSON，含编码、用例、请求次数、席位释放和账本状态。频率标记只证明下行送达，不能衡量自然度、语义质量或真实云端接入效果。

## Java 模式下的隔离电话验证

`tests/media/atd_java_loopback.py` 只用于带有 Java 控制扩展的工程。需要 Python 3.12 的电话测试工具、加载真实权重的 19300 和 19372、已构建的 JAR，以及**单独的本机测试数据库**。测试启动自己的回环网关和流式文字替身，不连接云端，不把数据库凭据交给声学进程。测试库会写入模拟用量。不得用正式模型配置代替测试配置。

1. 在独立空库执行 `deploy/mysql/schema.sql` 和 `deploy/mysql/example.sql`，核对示例地址为 `http://127.0.0.1:19400/v1/chat/completions`，模型名为 `mock`。只在该测试库启用 `local-test` 配置并递增版本。该示例采用零费率。使用库管理员核对配置和请求表。
2. 在终端设置该库的 `MJSIP_ATD_DB_URL`、`MJSIP_ATD_DB_USER` 和 `MJSIP_ATD_DB_PASSWORD`。确保回环端口 19400 和 UDP 46230–46249 空闲。示例假设启用后版本为 2。

```bash
MJSIP_ATD_DB_PROFILE=local-test python3.12 -B tests/media/atd_java_loopback.py --version 2
```

验证包括两种 G.711 编码、打断换题、空流后再次提问、上游 503 后重新提问。测试核对第二轮上下文、每通请求数、下行声音内容、挂断后会话与席位归还。`--initial-silence` 可设置首句前静音秒数。`second_commit_to_content_ms` 只计第二轮确认提交到中控发出有效内容的时间，不含此前的静音等待、判轮、全部生成时间或终端播放缓冲。

### 跨日额度的隔离验证

只在一次性隔离 MySQL 中预置合成记录，不要把测试金额写入日常库或评测库。沿用受管日常模式的合法配置和上限。准备相同配置名、不同请求编号的三条合成预占，创建时间分别在北京时间零点前一微秒、零点整和之后一微秒。每条在本例独自占满当天额度。其他配置使用不同的标识，不能计入本配置。

[DailyBudgetProbe](../../src/test/java/com/remond/speechgateway/provider/atd/store/DailyBudgetProbe.java)只调用真实接通检查，不建立模型连接。将网关测试类、主类及原有运行依赖放到测试类路径，使用私有临时库的连接环境运行 `com.remond.speechgateway.provider.atd.store.DailyBudgetProbe --isolated open`。先只放入前一日记录，五个时区都应允许接通。加入零点整的占位后用 `--isolated blocked`，五个时区都应拒绝。确认前一日未发送并释放后仍应拒绝。保留零点后一微秒的记录并释放零点整的记录，仍应拒绝。单独检查两条当天记录都释放后的重新接通。

补测多线程在只剩几笔额度时同时请求。核对所有获准与被拒绝的请求数，重复相同实结只记一次，未知占用不能在没有确定回执时释放。另做接通、预占和结算的交替计时。让两个版本面对相同历史量，费用记录与语音模型调用分开对照。

### 答复尚未到达时的回归

固定同一来电、编码和语速，分别让第二次开口落在等待首字、等待合成和正文播放中。交还话权、近端交谈、提问、否定和改口要分别验证。检查确认附和以后是否仍由原来的请求作答，是否清掉旧队列，是否产生第二个正式提交。仅凭请求数无法判断是否重复回答，已被撤回的预取要分列。

分别安排首次提问、上一答途中插话和上一答自然结束后继续咨询。后一问先问一件事，停一下再补条件。核对文字入口收到了哪些版本、最后一次正式提交和实际发出的分句。原先等待答复时还要检查应声有没有误撤原答。同样的文字可能被重新请求和朗读，仅凭听到了熟悉的内容无法证明原请求保留。

承接语从接听轨上单独量时，和该轮的正文首句、内容、结尾分别核对。正文如果在提示开始后才备妥，另记就绪到提示结束之间的时间。它能说明播放通道占用了多久，不能替代同一来电关闭提示后实际到达时间的差值。

## 隔离电话的双轨采集与复核

`tests/media/atd_gpt_phone.py` 只拨本机 9989。先按[隔离绑定](../deployment/java-control.md)启动单独的网关、测试数据库和模型服务。确认模型、预算、用途与样本授权。工具不会替你切换模型或策略。普通运行不要开启测试标识。用同一个输入文件、编码和观察长度配对，按组交替顺序。每个批次使用独立输出目录，避免覆盖失败尝试。

每行一条 JSON，声明 WAV 内第二问的标注起止和固定观察长度，单位为毫秒。支持单声道及指定声道的 16 位 PCM。来电端固定发送，不能依据下行声音移动追问。还可用 `first_wav`、`second_wav`、`first_at_ms` 和 `second_at_ms` 代替整段 `wav`。

```jsonl
{"id":"qa1","wav":"qa1.wav","codec":"PCMA","cue_ms":7200,"end_ms":9800,"window_ms":21000}
```

```bash
: "${ATD_CASES:?清单路径}"
: "${ATD_LOG:?该测试网关独占的标准输出文件}"
: "${ATD_OUT:?请指定新的本机私有输出目录}"
umask 077
args=(--manifest "$ATD_CASES" --log "$ATD_LOG" --out "$ATD_OUT" --arm standard
      --sip-port 15089 --http-port 19792 --detector-port 19300 --extend-ms 6000)
python3.12 -B tests/media/atd_gpt_phone.py "${args[@]}" --check-only
# 确认授权和实际网关配置后拨号
python3.12 -B tests/media/atd_gpt_phone.py "${args[@]}"
```

左声道为来电人发出的 G.711 解码音频，右声道为接听端实收。检查 `input`、`encoded_sha256`、`wav_sha256`、`gaps`、`released` 和 `failures`。无人声重叠时不能计打断收益。叫停、附和、旁话和单轮提问有各自的预期提交次数，不应套用二次问答判据。

| 观察量 | 使用方法 |
|---|---|
| 首声和停声 | `new_voice_ms - followup_end_ms` 与 `old_end_ms - followup_start_ms` 是实际声学边界的口径。固定标注对照用 `new_voice_ms - end_sent_ms` 和 `old_end_ms - cue_sent_ms`，可避免发包漂移被算成模型等待。另存未校正原值，不能把首个帧回执或提示音当成有效回答 |
| 文字完成和播完 | `response_limited`、固定窗口 `done` 和延长窗口 `done_extended` 独立判断。输出受限且仍有未播内容时两者同时保留。无声、未完成或证据缺失均单列 |
| `ATD_TIMING … model` | 仅测试绑定启用。`draft` 标记是否起草。`warm` 为 0 未尝试、1 成功、2 失败。`warm_us` 是最近一次实际预连接耗时。`reused` 按租到的底层套接字与上次可观测连接是否相同判定，证据不足时省略 |
| 文字阶段 | `queue_us` 是任务排队时间，`reserve_us` 与 `settle_us` 是预占和结算耗时。`http_at_us` 与 `first_at_us` 都从请求入队起算。两者的差包括连接和供应商出字等待，无法直接分解成纯模型推理耗时。只有本地答复的轮次标记 `reply_local`，没有文字请求 |
| 时序和缺失 | 计时打印使用有界后台队列。用通话标识、请求所属轮次和单调时间关联，不能依据文件相邻行归属。缺失不能填为零，预热成功不代表正式请求复用。业务日志不包含转写、模型正文或凭据 |

## 媒体回归

macOS 的浏览器自检将网关子进程的 PATH 限定为系统目录，Java 仍用启动前选中的绝对路径。必须看到 ICE、DTLS 完成并收到双频返听，单看候选对连通不能作为通过依据。

先按[扩展构建](../deployment/optional-media.md)执行 `-Pmedia-engine verify`。普通构建可验证无扩展时的 G.711 和原有接口。扩展回归额外检查原生加载、语音概率、双讲、重启、RTP 时钟和 RTCP 报告。以下命令在工程根目录执行，使用 JDK 21、Python 3.12、FFmpeg 和本机 libopus 共享库。若系统找不到动态库，可用 `TEST_OPUS_LIBRARY` 指定其路径。无需浏览器或日常模型。

```bash
source scripts/toolchain.sh
cd tests/media
python3.12 -B -m unittest atd.test_gpt_phone
python3.12 -B -m extended
python3.12 -B -m extended.interop
python3.12 -B -m extended.interop --fixed
```

[扩展话机](../../tests/media/extended/__main__.py)用新回环实例和临时目录。G.722、G.729 由 FFmpeg 解码，Opus 用独立 libopus 句柄。逐一检查 SDP、RTP 时间戳、序号、音频频率、双方桥接与释放。另测 40 ms Opus 请求和仅 G.711 策略拒绝。单独对允许录音的宽带探针核对两种采样率、左右声道中的 4.6 和 5.1 kHz 标记以及原生帧数。停发后的三帧内允许补声，不能把它们计入原包数。G.729 上行测试音来自制品内的编码器。

[调度交接回归](../../src/test/java/com/remond/speechgateway/media/MediaCoreSchedulerLifecycleTest.java)在媒体阶段注入一次 85 ms 停顿，复核输出结束到下轮输入的最短交接时间。结合[真实 RTP 发包测试](../../src/test/java/com/remond/speechgateway/media/MediaCoreRtpIntegrationTest.java)核对持续音频的序号、时间戳、发送节拍和发送回调。调度停顿与主动静音抑制分开分析。

[双时钟重协商](../../tests/media/extended/interop.py)在宽带优先的临时分机同时声明 Opus、G.711 和两种电话事件。10、30、40 ms 各验 PCMA 和 PCMU。重发相同 re-INVITE 检查幂等，撤掉已用的 8 kHz 电话事件检查 UPDATE 返回 488。拒绝前后各发送 12 个顺序音调，信令往返期间话机按原时钟发送静音 RTP，第二组音调发送前必须已收到回执。核对所有标记音和跨段时间戳，再用原载荷号复核按键去重与资源释放。

[变长话机](../../tests/media/extended/interop.py)使用 10、20、30、40 ms 的 PCMA 与 PCMU。核对上下行时间戳、两种时钟策略、标记音顺序、换端后旧端口无音、保持方向、全零地址、异常提议拒绝、重传、UPDATE、按键去重及会话释放。发端最大定时偏差单列，避免把测试进程迟发计作网关处理时间。

[浏览器验收](../../tests/direct/browser/verify.py)提供 `rtc` 和 `load`。前者连续两次使用控制台同一自检模块，核对缺票、无效 SDP、过期编号及媒体余量。后者核对多个独立返听频率、实际选路和收包。默认只用本机直连。中继验收需自行启动只接受本机测试的 TURN 服务，提供 `RTC_TEST_TURN_PORT` 与私有环境变量 `RTC_TEST_TURN_SECRET`，再运行 `python3.12 -B tests/direct/browser/verify.py load rtc`。此模式必须实际选中 relay。退出后删除临时凭据并关闭独立测试服务。公网 NAT、免提扬声器与真人双讲仍需按实际设备核对。

按下文的隔离 MySQL 条件准备 `MYSQL_HOME`。在 `tests/media` 下运行 `python3.12 -B -m extended.digits`，使用测试剧本发送 8 kHz 与 48 kHz 电话事件，核对一次按键只触发一次菜单跳转并实收回应。设置 `MJSIP_TEST_MEDIA_ENGINE=1` 可让原有 `atd.playbook`、`atd_fault_loopback.py` 和直连浏览器测试在隔离网关启动时启用媒体扩展。用 `DIRECT_JAR` 明确选择同一份待验制品。

## 可选媒体与直连验证

所有入口使用独立测试实例。确认回环端口空闲，使用合成来电和临时输出目录。使用 [Java 21 制品](../deployment/reproduce.md)和 [可选媒体组件](../deployment/optional-media.md) 的匹配版本。

| 入口 | 所需条件和判据 |
|---|---|
| [上行对照](../../tests/media/denoise_perf.py) | Python 3.12、NumPy、websockets 同步客户端、FFmpeg、9904 拨测样本和原生库。`CALL_TEST_ROOT` 默认指向相邻 `mjsip-call-test`，读取 `site/samples/order-2.wav`。HTTP 24988、SIP 24970、RTP 47000–47099，回环接收器临时收集本批 SDK 回执。原声和降噪各用 1、4、8 路 PCMU，检查波形匹配、回退和通话回收。结果写入 `DENOISE_LAB` 或 `target/denoise-perf` |
| [浏览器拨测](../../tests/direct/browser/verify.py) | Python 3.12、Node.js、Playwright、无头 Chromium、OpenSSL 和相邻拨测站静态资源。HTTP 18278、SIP 15978、RTP 47300–47339。`PW` 可指定 Playwright 模块路径，`BROWSER_BIN` 可指定浏览器。模拟模型只监听本机。`DIRECT_JAR` 可显式选择待测制品 |
| [并发返听](../../tests/direct/browser/load.cjs) | `load` 用不同测试频率检查串音、收包与挂断后的可用名额。`RTC_LOAD` 默认 8 路，范围 1 到 12。`RTC_SECONDS` 默认 30 秒，范围 10 到 1800 秒 |
| [电话控制夹具](../../tests/direct/controls.py) | 由隔离拨测驱动调用 `exercise`，传入场景、临时目录、临时授权和浏览器回调。覆盖注册、桥接、排队、超时与回切。禁止将日常坐席口令用于试验 |
| [双接入探针](../../tests/direct/relay/RelayProbe.java) | 仅在[中继测试](../direct-relay.md)的独立容器中使用。只读挂载测试身份到 `/node`，每个容器独占 `/tmp`。角色 `p` 为主接入，`s` 为备用接入，`x` 验证错配拒绝。按频率、会话标识和最终回收确认接续 |

```bash
python3.12 -B tests/media/denoise_perf.py
export DIRECT_JAR="$PWD/target/mjsip-media-gateway-0.1.0-SNAPSHOT.jar"
python3.12 -B tests/direct/browser/verify.py keys captions page seat load
```

`peer` 仅在明确提供 `ACTIVE_CALL_BIN` 时启用，另用 HTTP 18431、SIP 15972、RTP 47400–47439。可选构建与回退见[直连部署](../direct-local.md)。`portal` 需要相邻拨测页已挂载到本机 8080。若需保留本批测试结果，将 `BROWSER_EVIDENCE` 设为尚不存在的私有目录；默认在退出后回收。
