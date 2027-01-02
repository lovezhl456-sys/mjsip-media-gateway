# 一通电话如何在 Java 和 Fish ATD 之间流转

从[号码选择与事件处理](java-control.md#从号码到媒体回执)开始阅读。装配入口是 `BackendRouter`，话轮命令和发送回执继续由原单通队列处理。外部观察者各自使用有界队列，不改变图中模型和媒体的主路径。

[文档目录](../README.md) · [离线横版图](java-atd.html) · [消息协议](../atd-cascade.md) · [部署拓扑](../deployment/README.md) · [接通、重问与结束](atd-failures.md)

**Java 统一持有通话和播放权。** 接入层知道对方是谁、该往哪里发声音。会话层知道当前是谁在说、哪一句可以播。模型层只返回判断、文字或合成音频。一个模型请求失败时，通话仍有独立的生命周期。

Java 在允许请求模型前，先检查本通配置与可用余额。普通回答进入独立文字组件。明确的受保护回答在 Java 内生成，直接进入同一分句授权和合成队列。临时故障允许原通重问，无法恢复时由独立提示接管播放，见[故障状态图](atd-failures.md)。

图中按职责画出模型调用。选用[统一网关工作流](../atd-cascade.md#统一网关工作流)时，声音、判轮和文字分别从同一回环端口进入。SIP/RTP、数据库和播放决策保持独立。日常 GPT 和评测 GPT 分别登记，网关统一执行语音日额度，原始语音不送给文字模型。检测器只给出标签与概率，Java 根据采样时钟生成话轮事件。Java 体验组合同时启用[识别和检测两条判轮路径](java-control.md#识别与判轮并行)。检测器不可用时，Java 继续接收语音、复核转写、识别续说和打断。下图通向 Fish ATD 的两条连线仅在启用检测器时存在。

## 呼控与媒体归属

[通话控制](../operations.md)在建腿时固定缓冲下限、编码偏好和声学策略。按腿自适应时，实际目标可以随网络变化。CallDesk 校验命令和两侧版本，GatewaySession 管理当前媒体代次，CallControl 负责坐席尝试。信令采集和实际发包回执汇入 TraceHub，历史保存只在后台进行。人工接管使剧本旧计时与核对失效，返回后重新提示。

[SessionCreateCommand](../../src/main/java/com/remond/speechgateway/service/SessionCreateCommand.java)按手工、SIP、网页直拨和 WebRTC 分别构造输入。[OutputRoute](../../src/main/java/com/remond/speechgateway/service/OutputRoute.java)在本腿代次锁中决定发送权。原服务、提示和桥接对端互斥，输出静音或结束时全部拒绝。[SessionDownlink](../../src/main/java/com/remond/speechgateway/service/SessionDownlink.java)只处理已准入的语音帧、各自的重采样缓存和回执，媒体时钟仍归媒体端口。换代后旧帧无权重新排队。

[TurnFeatures](../../src/main/java/com/remond/speechgateway/provider/atd/TurnFeatures.java)在通话开始时确定判轮、播放和语音通道配置。ATD 单通循环按时隙处理开轮、提前准备、结束确认和漏事件恢复。播放回执先匹配当前回答，再由 [PlaybackEvidence](../../src/main/java/com/remond/speechgateway/provider/atd/PlaybackEvidence.java)分别记录首帧、非静音、有效正文与已发完整分句。确认剧本送达还要匹配批准的完整文字和最终状态。

### 一条接收腿的音频

[PacketEngine](../../src/main/java/com/remond/speechgateway/media/engine/PacketEngine.java) 在解码前按 SSRC 和 RTP 时间戳排包，按 Media Core 的 20 ms 节拍交付。真实原包与补偿、纠错、静音保留来源。单源宽带副本与窄带帧共用一份代次和回执。人工桥接直接交给另一腿，主叫回到语音流程后才继续识别。挂断释放缓冲、编解码器、回声和增益状态。G.711 入站可按实际包长拆分和拼接。换端与保持沿用原路由，方向切换时撤销旧代次。详见[音频处理](playback.md)和[接收时钟与协议](transport.md)。

## 可选的业务剧本

[9988 剧本分机](../playbooks.md)与 9989 共用准入和语音回执。`CallFlow` 固定一个版本，消费正式识别、按键、独立计时和带编号的后台结果。已批准话术直接走分句与合成。改口撤回上一请求的播放资格，写回执单独落盘。只有人工桥接成功后才进入人工服务。挂断停止定时和播报，摘要独立投递。下方逻辑图仍以普通 9989 为主。

## 诊断旁路

[历史对话与单通追踪图](../diagnostics.md)单独说明观察路径。日常席位准入时分配内部通话编号，接听、判轮、转写、模型、合成和发声回执在原业务决策点记录。事件在内存中按通聚合，结束后经后台写入独立 MySQL 表。网页只读统计和自检证据，不持有播放权。该旁路不改变下方实时媒体链路的方向。

[TEN Q4](../deployment/ten-turn.md) 只处理本机单段转写，不参与正式回答。复核与既有判轮并行，未匹配或迟到的标签不延后提交。

## 逻辑架构

[上行附加证据](../deployment/caller-evidence.md)从回声过滤后的同一份音频分支。WebRTC VAD 在通内计算，CAM++ 经独立回环进程异步返回。Java 复核短稿、已播上下文、当前窗口和证据时效，挂断释放参考。VoxLock 只接收离线混音。

本图描述 9989 主链路。按分机选择的上行降噪和独立 Live 文字委派见[可选路径与数据流](../deployment/optional-media.md)，两者不改变 ATD 判轮协议。

```mermaid
flowchart LR
  caller["SIP 电话 / WebRTC / 网页语音测试"]
  subgraph java["Java 语音中控"]
    media["接入与媒体<br/>MjSIP · Media Core / voice-test-ws"]
    sessionCtl["会话、判轮和回答控制<br/>AtdSpeechCall · JavaSpeechController"]
    llm["独立文字组件<br/>voice-llm"]
  end
  subgraph python["本机 Python 模型推理"]
    atd["Fish ATD（可选）"]
    asr["SenseVoice · Qwen3-ASR"]
    tts["Kokoro"]
  end
  db[("中控专用 MySQL")]
  model["正式回答模型"]
  cue["本机可选 0.5B<br/>承接语选择"]
  ten["本机可选 TEN Q4<br/>判轮 19384"]
  llm -->|当前短稿| ten
  ten -.->|句末意见| llm
  caller -->|信令与上行| media
  media -.->|下行语音| caller
  media -->|音频与回执| sessionCtl
  sessionCtl -.->|播音或撤回| media
  sessionCtl -->|语音与播音状态| atd
  atd -.->|逐拍标签| sessionCtl
  sessionCtl -->|识别窗口| asr
  asr -.->|转写文字| sessionCtl
  sessionCtl -->|待合成分句| tts
  tts -.->|合成音频| sessionCtl
  sessionCtl -->|预占与结算| db
  db -.->|配置与额度| sessionCtl
  sessionCtl -->|提示与取消| llm
  llm -.->|增量与用量| sessionCtl
  llm -->|文字请求| model
  model -.->|文字流| llm
  llm -->|当前普通问句| cue
  cue -.->|短语或静默| llm
```

实线表示请求，虚线表示返回。图示为 [Java 控制模式](java-control.md)。ATD 连续接收语音，语音推理进程只接收当前识别窗口或单个待合成的分句。两个进程共用一套模型环境。主识别可以在同一短窗内合并计算，不跨请求保留词元或复用转写。业务状态、预算、模型选择与外部连接归 Java 管理。旧版双 WebSocket 接口另见[兼容协议](../atd-cascade.md)。

### 慢回答期间的播放权

Java 先用原始来电判断权限和业务限制，再按当前话题整理生成输入。对预约意向分别保留日期、时间、人数、座位和未决项。来电人改口或撤回某一项后，生成与播放都要核对[仍有效的条件](replies.md#撤回一项修改后哪些条件还有效)。没有完整发出的分句不会写成助手已经说过的话。明确换题时，不能从旧答中猜测“那个”指什么。

启用[电话体验策略](../deployment/experience.md)时，普通问句提交后分两路处理。正式回答可以接管相同草稿的预合成。独立的本机短语选择器只收到当前普通问句，输出必须命中已安装的短语。Java 对照近端静音时长、话轮、正文进度和播放权决定是否放音。主答无需等待短语模型返回。

- 正文已有文字或来电人再开口时，撤销尚未播放的承接语。若已开始播音，主答可以并行合成，按序接在短语之后。
- 持续插话时，撤回承接语尚未发出的帧。单独听过提示时，仍按正文未起播保护原有请求。主答按独立的让话判断暂停、恢复或撤销。挂断关闭本通短语请求、定时器与 HTTP 客户端。
- 让对方继续讲的应声保留正在等待的原问题。只在判轮时处理重复起音，继续补充条件或改问时仍可改判。参见[待答与重新开口](playback.md#回复还没有开始时怎样保留原问)。
- 每通最多播一次。短语帧计入回声参考，单独记发帧回执。只有正式回复更新答复交付和已说内容。短语之后若模型空答，仍按[无声故障策略](atd-failures.md)处理。

## 接入模式

| 模式 | 信令和媒体走向 | 由谁负责 |
|---|---|---|
| 既有交换机接入 | 来电 → FreeSWITCH → Java SIP/UDP 与 RTP | 上游保持原拨号和接入策略，Java 接管送到本路由的媒体与语音业务 |
| SIP 直连 | 电话终端 → `SipUdpServer` → `SessionManager` | MjSIP 处理事务与对话，Media Core 管理端口、协商格式、RTP/RTCP、DTMF 与调度 |
| [网页语音测试](../deployment/voice-test.md) | 8080 → `VoiceTestSocket` → `SessionManager` | 独立 `voice-test-ws` 处理同一连接上的 SIP 和完整 RTP，`WsRtpMediaSession` 负责 PCM、播放代次与回执。仅与原生 9989 共享席位和会话层，不分配 UDP 端口 |
| 浏览器直连 | SIP.js → `BrowserSip`，音频另走 WebRTC | Java 处理 SIP over WebSocket、ICE Lite、DTLS-SRTP，媒体仍进入同一个会话管理器 |
| 双接入和独立业务 | 两条浏览器连接 → 两个接入 → 一条业务内线 | 活动接入向业务发送上行。业务只处理一份用户语音。接入冗余不复制模型状态 |

`9989` 是被叫号码。实际执行业务的 Java 节点把它映射到 `atd-cascade`。独立中继方案下，接入节点可将同一号码映射为 `external`，转交业务节点处理。指定号码、开放浏览器准入和启动模型是三件不同的事。只配置 SIP 路由不会自动打开浏览器或坐席。

## 谁拥有状态

| 范围 | 关键对象 | 生命周期与约束 |
|---|---|---|
| 网关进程 | `SessionManager`、`MediaCoreRuntime` | 共享端口和调度资源。分机准入同时检查媒体位置与适用的 ATD 容量 |
| 一通电话 | `GatewaySession`、`AtdSpeechCall` | 一条电话会话绑定一路后端，独立持有判轮、推理与文字模型通道。保持、桥接、回切均在这一通的边界内处理 |
| 一次用户发言 | `AtdTurns`、`EndHold`、`OverlapFloor` | 用窗口编号、音频位置和识别修订号管理断句。预判可以撤销，续说能重新打开同一窗口 |
| 一次回答 | `Answer`、`SynthesisQueue`、`PlaybackEvidence` | 独立管理已批准文字、合成中分句、待播帧、在途帧和已完整发出的分句。禁止跨回答接收回执 |
| 多轮语义 | `AtdDialogue`、`TaskState` | 保留当前通话最近十组问答和业务状态。预约字段与普通对话分开维护 |
| Java 语音控制 | `RecognitionWindow`、`ReplyController`、`ConnectionHints` | 每通独立管理转写、草稿和预连接条件，丢弃已撤回请求的回调 |
| 文字服务与账本 | `MeteredModel`、`LanguageModel`、`VoiceStore` | 按请求预占，按可信用量结算。挂断后仍要完成已经开始的清算 |
| 推理进程 | `detector.py`、`speech.py` | 保存模型权重和流式解码需要的状态。所有来电独立初始化，识别与合成请求互不继承对话 |

**三个容易混淆的编号。** 识别窗口 `id` 标明“这句话属于谁”。播放代次 `generation` 标明“这一批音频还准不准播”。上下文版本 `context_version` 标明“准备草稿时依据的历史还算不算数”。同一句文字也可能因为后两者发生变化而需要重新生成。

## 一通电话的控制边界

1. `SessionManager.beginSipSession` 按被叫选择路由，申请媒体资源。启用直连策略时，处在建呼和清理中的 ATD 路由也占用席位。新呼叫不得借释放尚未完成的资源并发进入。
2. `SpeechBackendFactory` 选择 `ATD_CASCADE` 后构造 `AtdSpeechCall`。Java 模式校验判轮协议、语音推理健康状态、MySQL 配置和凭据绑定后，才把后端置为 `READY`。进程健康与语音可用是两层条件。
3. 采集、判轮、识别回调和播放回执从不同线程到达。会话控制把状态更新串行放入同一事件循环。模型推理仍在外部执行，网络或推理的迟到回调必须重新检查所属窗口与代次。
4. 通话内的回答可以被撤销。完成一轮要同时满足上游文字结束、合成队列耗尽、待播队列为空、在途帧归零。用户继续说话不需要重新拨号。
5. 挂断或不可恢复的通道故障使当前代次失效，终止语音连接并收回媒体和业务资源。SIP 的 BYE 结束对话，RTCP 的 BYE 表示媒体成员退出，二者具有不同职责。

[判轮与定稿](turns.md)、[回答授权](replies.md)和[让话与恢复](playback.md)共享同一通话的版本和发送进度。首问预取只建立候选，授权核对决定可播放的文本，插话处理决定剩余帧是否继续发送。各项开关、作用范围和回退条件见[部署参数](../deployment/configuration.md)。

## 转人工时，谁继续听

`GatewaySession.hold()` 推进代次并停止原来的收听和播音。人工坐席就绪后，`bridgeTo` 先设置时间边界、清掉旧上行，再让两个会话相互转发。只有双方仍指向对方、都处于活动状态、帧时间不早于切换点且音频规格匹配时才通过。人工对话期间的桥接语音不会按 AI 正常上行发送。

`resume()` 再次推进代次，通知话轮控制器进入人工回切后的状态。原先未播完的音频不会重新排队。若只有接入进程失效，可以有条件地接续同一业务内线。若持有模型上下文的业务进程退出，接入冗余不能凭空还原它的语义记忆。

[分机、坐席与双接入](../direct-local.md) · [独立业务节点](../direct-relay.md)

## 语音处理的四个问题

| 决策 | 依据 | 深入说明 |
|---|---|---|
| 可以开始准备答案了吗 | 人声、ATD 事件、转写稳定性、未完句与敏感条件 | [话轮判断](turns.md) |
| 正在播放时该停还是该继续 | 近端声音、短段意图、主识别和 ATD 近期证据 | [打断与回执](playback.md) |
| 能直接用提前生成的声音吗 | 文本、约束、代次、历史、语言和语速是否匹配 | [回答生成](replies.md) |
| 本轮没有声音要不要结束通话 | 故障发生在生成、播放、传输还是判轮通道 | [故障边界](../verification/README.md) |
