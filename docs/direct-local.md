# 本机 SIP 与 WebRTC 直连

[技术文档](README.md) · [语音业务架构](architecture/README.md) · [部署配置](deployment/README.md) · [独立业务中继](direct-relay.md)

Java 可在本机直接接听 SIP 电话和浏览器来电，并在同一会话内处理保持、转接与回切。浏览器直连默认关闭。独立 WebRTC 可使用[登记的 ICE 服务与 TURN 中继](deployment/configuration.md#浏览器-ice)。公网 WSS、运营商中继、实际 NAT 连通性和跨机高可用需另行部署与验收。

## 两条入口如何共用一通电话的生命周期

~~~mermaid
flowchart TB
  W[浏览器 SIP.js] -->|SIP over WS| B[BrowserSip]
  P[SIP 电话] -->|SIP UDP| S[SipUdpServer]
  B --> M[SessionManager]
  S --> M
  C[CallControl] -->|本机外呼| U[LocalOutbound]
  U --> M
  S -->|登记与到期| D[DirectDirectory]
  U --> D
  M --> G[GatewaySession]
  G -->|同一端口池与时钟| R[MediaCoreRuntime]
  R -->|ICE Lite 和 DTLS SRTP| W
  R -->|协商的 RTP 音频| P
  G --> A[ATD 或回声]
  G -->|保持期间双向 PCM| T[坐席的 GatewaySession]
~~~

浏览器路径为同源的 /direct/sip 或兼容路径 /mjsip-call-test/sip，子协议 sip。每个连接限一个对话，多个连接同用原有会话索引。只接受单音轨、sendrecv、rtcp-mux、指明 PCMU、PCMA 或已启用的 Opus 的 WebRTC offer 和 SHA-256 证书指纹。浏览器在 ACK 后开始媒体。关闭连接、超时、拒接、取消和挂断都调用原会话清理路径。没有为浏览器再分配一套媒体池。内部的 codecView 只向格式协商器描述编码，网络应答始终使用 WebRTC SDP。启用[原生扩展](deployment/optional-media.md)后默认优先浏览器提供的 Opus，按本次 PT 和时钟应答。`voice-test.v1` 网页拨测仍使用有序 G.711。

- 用 GET /v1/sessions 和 GET /v1/sessions/{id} 查两种入口。浏览器的 remote_rtp_address 标成 webrtc:127.0.0.1，实际选定的远端端口以浏览器统计为准。POST /v1/sessions/{id}/interrupt 切换播放代次，DELETE /v1/sessions/{id} 挂断。
- 启用直连后，来自已登记浏览器源的 `POST /direct/ice` 需带 `X-Voice-ICE: 1`。应答为禁止缓存的浏览器连接配置，传给 `RTCPeerConnection` 或 SIP.js 的 `peerConnectionConfiguration`。不接入该配置的客户端继续使用自己的候选策略。
- GET /direct/status 返回当前浏览器数、已释放数、共用媒体余量和 ATD 席位配置。GET /healthz 的 acceptingNewCalls 用于通用建呼容量。ATD 准入另按路由核算，在同一登记锁下计入建呼中和清理中的所有 ATD 路由，默认一个席位，可显式设置 gateway.direct.atd-capacity。
- 对等待 AI 回答较长的路由，可显式设置 gateway.routing.routes[9989].idle-keepalive=true。WebRTC 在空闲的每个 20 毫秒节拍送静音，业务音频优先。G.711 静音负载约 64 kbit/s，另有协议头和加密开销。普通 UDP 电话仍沿用原来的两帧起始静音和约 250 毫秒间隔保活。开关未启用时都按需发包。
- 录音沿用 gateway.recording.directory 和 gateway.recording.session-ids 的精确名单。X-Mjsip-Probe 必须是 probe- 加 32 位小写十六进制字符串。左声道是收到的 PCM，普通 G.711 RTP 右声道用实际发送包解码，扩展编码及 SRTP 右声道在成功发送回执到达后写编码前 PCM，帧表的序号与时间戳记 -1。终端解码、缓冲和播放体验须另取浏览器接收轨验证。

## 启动最小回环环境

在网关根目录运行以下命令。使用 JDK 21、已有 Maven 依赖和 OpenSSL。只在单独的临时目录创建短期证书，确认端口空闲后运行。使用已安装的直连 JAR。该命令只启用回声，未启用分机控制或外部模型。

~~~bash
source scripts/toolchain.sh
jar="$PWD/target/direct/mjsip-media-gateway-direct.jar"
test -r "$jar" || exit 1
(
  set -eu
  umask 077
  dir="$(mktemp -d)"
  trap 'rm -f "$dir/key.pem" "$dir/cert.pem" && rmdir "$dir"' EXIT
  cd "$dir"
  openssl genpkey -algorithm EC -pkeyopt ec_paramgen_curve:P-256 -out key.pem
  openssl req -new -x509 -key key.pem -days 1 -sha256 -subj /CN=127.0.0.1 -out cert.pem
  HTTP_PORT=18278 SIP_PORT=15978 RTP_MIN_PORT=47300 RTP_MAX_PORT=47319 SPEECH_MODE=external \
    java -jar "$jar" --gateway.direct.enabled=true \
    --gateway.direct.certificate=cert.pem --gateway.direct.key=key.pem \
    --gateway.direct.browser-routes=9901 '--gateway.routing.routes[9901].mode=local-echo'
)
~~~

HTTP、SIP 与 RTP 绑定和宣告地址都必须是 127.0.0.1。显式给出浏览器允许的号码。原有 HTTP 会话管理接口仍是本地信任模型，不得通过代理暴露给其他主机。上述最小启动只提供接口，浏览器页面由本机拨测启动器提供。要开通 9989 还需配置本机 ATD 与语音后端、增加 atd-cascade 业务路由并加入浏览器准入表，参见 [ATD 级联说明](atd-cascade.md)。

## 呼叫控制、分机登记与接口

额外启用 gateway.direct.control-enabled=true 并配置以下属性。令牌通过环境变量分别提供，每项使用互不相同的随机值，32 至 128 位字母、数字、下划线或连字符。不要写入命令参数、日志或版本库。

| 属性 | 本机示例 | 含义 |
|---|---|---|
| gateway.direct.agents | 7001,7002 | 可登记的分机，与业务路由不得重号 |
| GATEWAY_DIRECT_AGENT_KEY_7001 和 GATEWAY_DIRECT_AGENT_KEY_7002 | 每席独立随机值 | REGISTER 的 X-Direct-Token |
| GATEWAY_DIRECT_CONTROL_TOKEN | 单独随机值 | 控制 API 的 Authorization Bearer 凭据 |
| gateway.direct.trunk-number 和 gateway.direct.trunk-port | 8800 和 15979 | 该入局号码只允许指定回环源端口，出局也固定到此端口 |
| gateway.routing.routes[8800].mode | local-echo | 入局中继的本机回声业务 |
| gateway.direct.bridge-route | 9902 | 内部第二条 SIP 腿，禁止直接拨入 |
| gateway.routing.routes[9902].mode | external | 桥接期间不给坐席腿启动模型 |

分机向本机 SIP 监听端口发送 REGISTER。From 和 To 的地址为 sip:7001@127.0.0.1，Contact 为 <sip:7001@127.0.0.1:实际源端口>，Expires 为 0 至 3600 秒，0 注销。相同 Call-ID 续约需递增 CSeq。只支持单个 Contact，凭据经本机 UDP 明文传送。不能将这套凭据方案用于跨机线路。

| HTTP 方法和路径 | 请求内容及含义 |
|---|---|
| POST /v1/direct/calls | {"target":"7001","route":"9901"}。仅允许已配置的分机或中继，业务路由必须在浏览器准入表中 |
| GET /v1/direct/calls/{jobId} | 查看 queued、dialing、connected、bridged、ended 和结束原因 |
| DELETE /v1/direct/calls/{jobId} | 取消排队、撤销呼叫或结束第二条腿 |
| POST /v1/direct/sessions/{sessionId}/hold | 本机暂停收听及播放，清空旧代次 |
| POST /v1/direct/sessions/{sessionId}/resume | 恢复单独保持的会话 |
| POST /v1/direct/sessions/{sessionId}/transfer | {"target":"7001"}。原线路保留，坐席接听后双向传送 PCM |

外呼通过无 SDP 的 INVITE 发起，要求对端在 2xx 中给出单路 G.711 SDP 和与原目标一致的 Contact，ACK 携带应答。只处理固定对端，不跟随重定向。8 个呼叫工作线程，最多 32 个在途或排队任务，同一目标串行，不同目标可并行。离线或忙时按目标排队，15 秒未分配则结束，已拨出 5 秒无应答结束。最近 128 个已结束任务留在内存。

保持与转接在网关内部控制媒体，不发送 hold re-INVITE 或 REFER。主叫先挂则释放坐席腿，拒接、超时、撤销或坐席先挂都尝试恢复原语音链路。每次切换切断旧代次的音频，双向桥接不把谈话送入原模型。原 AI 会话在转接中继续占用席位。会话不跨实例复制，重启后分机重新登记。

## 浏览器入口与人工坐席

在配套 `mjsip-call-test` 工程中，浏览器单接入可使用下列命令。依赖已经就绪的本机判轮和语音服务。单独写在另一条 Java 命令前的变量不会传给这个启动器。

~~~bash
set -eu
export MJSIP_ATD_PORT=9300
export MJSIP_SPEECH_PORT=9372
export MJSIP_SPEECH_LIMIT="${CALL_USD:?需与本机语音服务限额匹配}"
bash start.command direct --atd
~~~

这里的两个端口应与实际模型服务相符。拨测站启动器的 `--check-detector` 只适用于 `--dual --atd` 且未启用 `--full`。Fish 级联启动器也有同名选项，两者的入口和条件不同。

相邻仓库运行 `bash start.command direct`，默认只开回声 9901 和坐席 7001。浏览器来自本机 18278 或显式启用 gateway.direct.workbench 后允许的两个本机 8080 源。GET /direct/status 提供 routes、assistance 和可用容量。Java 原生探针开放当前 WebRTC 会话的 translation 和 live-probe 两个只读视图，Active Call 依下述分机白名单转发。按键协商采用 [RFC 4733](https://www.rfc-editor.org/rfc/rfc4733.html) 的 telephone-event/8000 动态载荷。同传语种沿用 X-Mjsip-Translation，错误组合返回 488。

- 配置 gateway.direct.web-seats、assistance-seat、bridge-route 和逐席口令后，坐席从 /mjsip-call-test/direct/seat.html 上线。GET /v1/direct/seats/{seat} 查询队首，POST 对应来电的 accept 或 reject，按席鉴权。接听时返回有时效的一次性凭据，SIP 携带 X-Direct-Pickup，接通媒体后才桥接。
- 主叫用 X-Direct-Help 随 INVITE 声明随机凭据，/direct/help 下的 join、status 和 leave 只识别本次通话。结束后凭据失效。单个坐席拒接只移除该席资格。候选席全部拒绝、超时、人工通话结束或已接听坐席离线时，主叫尝试恢复仍有效的原业务。继承原来电身份和会话，禁止用自动重拨掩盖掉线。
- 可选 gateway.direct.active-call-enabled、active-call-port、active-routes 把指定浏览器分机以同机早发 SDP、PCMU 转到 Active Call。只在该路径认可显式的相邻 RTCP 端口，原有 UDP 接入和坐席协商不变。使用相邻工程 start.command direct --peer-echo 可隔离拨测 9921。
- ATD 从保持恢复后的第一轮在特定静音条件下可补回缺失的句末事件，仍需最终识别。用户继续说话会撤销候选。协商 recover_tts 后，本机语音服务用 tts.failed 携带当前 id 和已批准文本。Java 核对未完成分句，撤销该轮音频并保留呼叫。取消、旧代次和跨话路数据继续隔离。

## 直连范围与回退

- 浏览器直连和本机呼叫控制分别启用。退出专用进程并恢复原有启动配置，即可回到原接入路由。分机注册仅面向受控回环，不提供公网 SIP Digest 认证或完整的运营商交换能力。

协议参照 [RFC 7118](https://www.rfc-editor.org/rfc/rfc7118.html)、[RFC 3261 的注册和 INVITE](https://www.rfc-editor.org/rfc/rfc3261.html#section-13.2.1) 与 [RFC 3264 的保持协商](https://www.rfc-editor.org/rfc/rfc3264.html#section-8.4)。

## 浏览器状态等待

坐席空闲时 GET /v1/direct/seats/{seat}/next，在队首出现时立即收到状态。主叫 POST /direct/help/status?after=queued（也可用 answering、bridged）在状态改变后返回。原来的即时查询仍可用。等待通过 [Spring MVC 的 DeferredResult](https://docs.spring.io/spring-framework/reference/web/webmvc/mvc-ann-async.html) 实现，最多等待 10 秒后返回当前快照。每个坐席或转接任务至多四个等待，每种通知最多覆盖 64 个对象。超限返回 429。等待超时、关闭、来电结束都要释放对应的订阅。该通知只改变状态可见的时间，桥接仍等坐席准备好且收到实际媒体。

## 托管引擎、只读探针与独立归档

- 相邻拨测站可用 bash start.command direct --local-voice 隔离运行 9921 回声和 9927 真实本地识别复述。隔离 SIP 15972，HTTP 18431，外接服务分别用 5072 和 18131。WebRTC 未接通时忽略引擎开头的全零 PCM，保留首个非零采样开始的欢迎语和停顿，上限 150 帧。接通后照常转发，不依赖响度阈值。
- gateway.direct.managed-peer 仅用于启动器托管的上述两条无状态分机。控制线程最多每 50 毫秒采样一次工作目录的 direct-voice.epoch，0 或不可读时拒绝接入该引擎。只有已接通内线异常消失且代次增加时，才在原 WebRTC 会话中清队列、新建内线。待新代次至多 6 秒，恢复呼叫等应答至多 3 秒。正常 BYE、业务拒绝或初始建呼失败不重试。不会恢复对话上下文或接管外部引擎。
- gateway.direct.active-http-port 只可选 18131 或 18431。GET /direct/probes/{id}/{kind} 要求当前 WebRTC 通话和严格格式的探针 ID。只代理 9925 翻译、9923 与 9933 实时、9920 对话、9920 与 9926 语音、9924 与 9934 订单五类探针的 JSON 数组，响应上限 512 KiB。拒绝重定向，不对工作台开放管理接口。
- 独立录音由启动器 --archive 显式启用，指定 gateway.direct.collector-port=19391、gateway.recording.directory 与 gateway.recording.browser-requests=true。浏览器仍需带合法探针并请求录音，使用 X-Mjsip-Record 或 Active Call 的原录音头。普通会话沿用精确白名单。只追踪事件不要求保存音频。工作台关联 Java、浏览器和 Active Call 的同通记录。崩溃后内线文件可能只有第一段，取证时复核 complete、dropped_frames 和浏览器实际收到的音频。
- 9927 额外要求同目录存在 direct-voice.ready 普通文件。托管的 ASR 或 TTS 子进程退出时撤回这一条路由，恢复后重开，不改变 Active Call 代次。检查子进程退出和重载后的健康接口，未覆盖进程存活但推理挂起。
- 仅托管的 9927 使用 ReadbackInput，在收到切换信号前留最多 8 帧，失联期间上限 50 帧且不超过一秒。重连后每收到一帧才发一帧，避免瞬间冲掉对端六帧队列。无声开头和足够长的全零静音可追平，连续讲话会暂时增加等待。外部打断、保持、桥接与返回清空暂存。受限于时长和来电时钟，长中断、浏览器不再送帧、重复故障均不能保证无损。托管的 9921、订单、外部引擎和其他线路不启用补送。

## 双接入和业务归属

| 功能 | 依赖和状态 | 失效时保留什么 |
|---|---|---|
| 单接入 | 主叫只持有一条 WebRTC 连接 | 入口失效后没有备用链路 |
| `--dual` | 主叫连两个接入，业务仍只有一份 | 一个接入失效时，另一端可接手续存的业务内线 |
| `--rearm` | 在双接入上重建备用 | 补位完成前只剩当前活动端，连续故障可能结束通话 |
| `--protect-seat` | 额外为坐席保留备用媒体和一次性接听资格 | 只有主叫、坐席及备用桥接均就绪后才具备相应保护 |
| `--recover-business` | 本机托管业务和转人工资格 | 可为新来电重建业务。原 AI 上下文不能复原，保留符合条件的人工接续窗口 |
| `--relay-dir` | 独立中继持有业务内线，两端使用独立证书身份 | 可承受一侧接入失效。中继和业务节点仍各有单点风险 |

### 双实例通话接续

相邻拨测站运行 bash start.command direct --dual --local-voice，同时启动两个本机接入进程。单实例入口仍保持原行为。两台 JVM 分别占 HTTP 18278、18279，SIP 15978、15979 和 RTP 47300–47379、47500–47579。每通受保护的来电各占一个位置和一条浏览器媒体链路，不会将两台的 40 个位置相加。

1. 拨测站为一次通话生成同一 probe ID 和一次性配对标识。启用时 /direct/status 增加 partnerPort 和 pairGroup。两个进程必须属于同一启动批次，分机匹配且有容量，浏览器才连接备用进程。两端各自建立 WebRTC 连接和自己的 SIP 对话。麦克风只需一次授权。播放、录音和音量设置共用一个浏览器输出轨。
2. 配对头 X-Direct-Pair 只在明确启用双实例时接受。9901 做两份本地回声，其余分机只由一个进程建立业务内线。Active Call 仍按原白名单选路。非中继模式下，独立 Java 业务由 `gateway.direct.java-routes` 选择，连接本机 SIP 15980、HTTP 18280。启用 `--relay-dir` 时，接入经双向 TLS 连接中继，由中继在业务节点创建唯一 SIP 内线。浏览器按键只经当前活动内线转发。查询字幕、委派和打断记录时校验本通标识、分机、事件类型及会话有效性。
3. 主实例把本机普通 SIP 内线标识、源端口、对端媒体参数及发送时钟放在启动器私有的 direct-pairs 目录。只在本机工作，不共享浏览器密钥，不记录语音到交接文件。父进程等到原进程实际结束后才通知另一台。接手方还会复核原 PID 已退出，独占认领，重新绑定原内线端口，沿用原 SIP Call-ID、RTP SSRC、序号和时钟。原内线不能接手时终止该路径，不为订单或对话重新发 INVITE。正常挂机和拒接不触发接管。
4. --archive 选定且页面勾选录音时，主轨写入 java，备用轨写入 java/standby。退出进程身份、批次和备用文件均核实后，独立归档进程可在 recovered 下对齐两份 Java 录音。原始文件保留。缺少崩溃实例的最终统计，恢复文件标记 partial 和 complete=false，不推定掉帧数为零。
5. 保护范围是已显示「主备媒体均已连接」的浏览器到接入进程链路。只启用 --dual 时，失去其中一端后，此通继续走存活的一端，新实例为后续呼叫服务。同一通第二次故障、两台同时失效、系统故障、进程卡死或业务端崩溃不在该保护范围。默认主动转人工前撤下备用，避免两条路径同时转交人工对话。不能保证故障处每帧无损，实际收音和切换间隙须另行检查。每个接入位置每次启动最多自动补位三次，避免失控拉起。

接入状态分别由 `DirectPolicy`、`BrowserSip`、`PeerProbes`、`PeerHandoff`、`PeerAudio` 和 `CallRecording` 管理。WebRTC 入口不得通过未鉴权的反向代理对外开放。

## 通话质量报告与挂断

`scripts/bootstrap-media-core.sh` 在独立目录应用固定版本的 Media Core 补丁。`media-core-rtcp-report-delivery.patch` 控制活动期报告投递。已运行的进程继续使用其已加载的实现。

- 会话中周期性发送 RTCP 报告，离开时只发送一次 BYE。迟到任务不能重新启用已退出的报告。活动时 UDP 发送异常会保留告警，下一报告周期继续尝试。挂断时对端端口或通道已关闭记为调试信息，其他发送异常保留告警。
- RTCP BYE 表示媒体成员退出，SIP BYE 表示对话结束。对端暂时不可达时，仍处于活动状态的报告任务可再次调度。
- 当前拨测页的「音频收发」标记反映媒体包。接收质量需在浏览器 getStats 单独核对 remote-inbound-rtp 和 remote-outbound-rtp 记录、实际播放时钟与返听，不能只看 SIP 接通。

## 挂断并发与可选的多次接管

- 依赖构建脚本最后应用 patches/media-core-udp-receive-lifecycle.patch。MultiplexedChannel 接收时保存通道引用，分发前与应答发送前检查原通道，已关闭的通道不能把旧包交给新会话。仅处理关闭时的 ClosedChannelException，其他 I/O 失败仍上报。
- 在相邻拨测站执行 bash start.command direct --dual --rearm --local-voice。启动器为每个接入进程分配独立标识，核验批次和进程后发布 ready 文件。BrowserSip 只为该模式返回 pairInstance 和 partnerInstance。原页面从存活实例确认新进程，随后再次核对另一端，使用原配对标识只补一条 WebRTC 备用连接。
- PeerHandoff 按退出进程认领一次。ActiveCallPeer 重绑成功后重新发布本机内线和发送时钟，下一次交接须持有新的退出证明。故障恢复仍需显示「主备媒体均已连接」。单边等待补位、双端同时退出、原业务丢失、跨主机以及未启用坐席保护的人工接听期间均无此保证。确认回到 AI 并恢复主备后，当前通话再次具备接管保护。
- 启用归档并勾选录音时，新备用段以独立目录保存在 java/standby 下。按同批次、同一通话、角色和进程退出证明校验，按 UTC 跳过已覆盖部分，记录新增长度和补零长度。只拼接到正常结束的末段。保留原文件，结果仍为 partial，掉帧数未知。时钟变动也会影响对齐。
- 另可加 --input-clock。scripts/build-direct-echo.sh 接受一个不存在的独立目录，用相邻 Active Call 固定提交和本地依赖离线构建，应用 patches/active-call/echo-clock.patch。核验后将该目录 target/debug/active-call 安装为网关下 target/direct/peer/active-call-clock，保留原 active-call。仅托管 9921 自回声且无 Agent 和待播帧时按来帧返回。

### 双实例内线端口归属

双实例下有下游的通话由 sip/PeerSockets 分配一组回环端口。候选范围为 UDP 47700–48211，每四个端口取前三个供 RTP、RTCP 和 SIP，末位保留不用。共 128 组可选端口，不增加接入容量。新来电在启动批次的私有目录中原子登记占用，遇到已占位置跳过，未使用端口复用。单实例不改变系统临时分配方式。

同一通接管须核对交接目录、通话标识、端口组及进程退出证明，保持原有三个端口。对 BindException 从等待 2 ms 开始退避，单次上限 20 ms，总等待预算约 240 ms。超过预算或身份不匹配时停止本次接管，不更换端口或重新提交业务。正常结束删除占用标记。原实例及其接手方同时丢失时可能需要重启这组隔离实例释放预留。

### 可选的接入进程预加载

在双实例重新建备模式追加 `--warm-spares`。例如在相邻 mjsip-call-test 中执行 `bash start.command direct --dual --rearm --peer-echo --input-clock --warm-spares`。默认关闭。在负责接入的两个 JVM 之外各启动一个 JVM，在媒体调度器、SIP 和 Web 监听启动前暂停。预加载占用额外常驻内存，不增加通话容量。

- 启动器仅对本次子进程开私有管道。原进程退出、退出证明存在且原 PID 已离开时才接受命令。首个服务启动成功后仍要验证同一批次及实例标识。预加载失败或备用失效时按需启动，维持每个接入位置三次尝试上限。
- 两端都可接入后串行补充后续预备进程。当前通话由另一条已连 WebRTC 链路维持。已恢复双连接只表示下一次有接管能力，不表示下一个 JVM 已预热。接连故障的第三次仍可能遇到冷启动。整机、业务服务、同一通话两端同时退出和未启用坐席保护的转人期间均无此保证。

### 定位音频间断

查看两个实例各自的 `/actuator/prometheus`。在稳定通话区间取累计量差分，进程重启要另起区间。计时器以秒为单位。60 毫秒为诊断分界，不改变播放或挂断行为。

| 指标前缀 | 含义 |
|---|---|
| speech_gateway_media_shard_output_interval_seconds | 同一调度分片两次输出阶段结束的间隔，首轮不计 |
| speech_gateway_media_shard_output_gaps_total | 上述间隔达到 60 毫秒的次数，包括无通话时的调度 |
| speech_gateway_media_callback_age_seconds | 单个 PCM 帧从采集到业务回调开始的时间，含录音登记和分发排队 |
| speech_gateway_media_callback_delays_total | 上述时间达到 60 毫秒的帧数 |

队列拒收另看 callback_drops 和 outbound_queue_drops。计数仅覆盖进程内部，定位收听异常还要对齐浏览器收发包、补偿样本、实际输出及引擎时间线。

### 从坐席回到 AI

仅使用 `--dual --rearm` 时，浏览器仅在当前通话收到 `active` 确认后重新申请备用。坐席排队、接听和人工对话仍为单线路，期间不另开备用。返回后可再次使用同一备用进程。该进程为每个新录音段分别创建带随机标识的目录，并在 capture.json 写入相同标识。兼容按进程号命名的录音段。只有原段已结束且完整、同一运行批次、目录及分段标识均匹配时才接受重复的备用进程号。发生接管的合并录音仍标为 partial。

### 接听中的同机接管

相邻拨测站在 `direct --dual --rearm` 后增加 `--protect-seat`。默认关闭。两端分别在 `/direct/status` 声明 `protectedSeat`。只有匹配同批、两个不同实例并启用恢复标识才能使用。具体命令与登录步骤见拨测站 README。

- 主叫以本通原有的临时凭据向备端 reserve。CallControl 保留该通最多 30 秒，不发布第二份队列。主叫把保留编号放进排队端 join 请求。队列沿用 15 秒，领取后接听限时 12 秒。仅登录端鉴权通过才签发一次性备用接听票。两端仍只存在一条下游语音业务内线。
- SeatPass 在启动器私有的 direct-pairs 目录内绑定批次、收发实例、两条连接共同的通话标识、配对值、保留编号及坐席。首个领取方必须成功删除票据文件。只有未绑定的主票可经同席位的 abandon 撤回。排队结束或主叫释放保留时清理未领取的票据，即使签发端已经退出也能回收。不要将该目录映射到静态网站。
- 每个接入 JVM 上分别占用主叫和坐席两个媒体位置。主叫和坐席在本机各有两条 WebRTC 连接，网页只播放活动端。主叫明确显示「人工通话主备均已接通」后可承受一个接入 JVM 退出。双方都声明 seatRearm 时，在本通人工对话内重新建立备用。只有双方均确认备用桥接后，才有下一次保护。未接通的请求不保证保留排队顺序。仍不覆盖整机或原下游退出。

#### 在人工通话中恢复备用

- 仅在 --protect-seat 生效时启用。主叫在新实例上以 reserve-next 申请本通保留，再在存活的对话上提交 restore。只接受本批匹配的新实例。SeatRearm 签发一次性的 12 秒接听票，票据不会交给主叫。原坐席通过每条坐席连接独立持有的临时凭据在 seat-next 取票。严禁记录 SIP 私有头、票据或登录口令。
- 坐席等待状态通知，再与新实例建立媒体。seat-state 确认桥接，失败时 seat-failed 通知存活端。不得重复入队、再次领取原来电或重拨业务。坐席和主叫都能主动结束。若此时仅主叫已恢复、原人工对话丢失，则尝试让主叫回到原语音业务。双方都失去连接时通话会结束。
- 两端均丢失后，AbandonedPeer 只在尚有托管进程运行时清理失去所有者的本机业务内线。检查父进程退出记录并等待 3 秒，复核原进程、业务代次、路由、原 SIP 对话与端口组，和正常接管互斥。只向本机托管端口按原对话发 BYE。进程无法启动、端口被占、证据不全或外部业务端不在此保证内。

### 9989 独立业务内线在停帧期间继续计时

双实例接入 9989 时，浏览器停发、麦克风静音和转人工保持都可能使内线收不到下一帧。句末判定仍依赖输入，已开始播放的回答可以独立续播，长时间无输入还会触发语音服务超时。仅这条本机 Java 业务内线启用 PeerAudio 的输入时钟。距离上次真实帧 60 毫秒后开始按 20 毫秒发送纯静音，收到下一帧后停止补帧。调度延迟不追发积压，交接后的新进程仍沿用原 RTP 序号和时间戳。

该时钟在业务内线发送端运行，不把人工段声音送入识别器，不改浏览器实收记录，也不延长已挂机通话。长停顿会增加本机 RTP 流量与语音判定开销。普通 9921 回声、9927、其他业务分机、单进程 9989 和传统电话保持原行为。

### 9989 回答在上行停顿时继续播放

ATD 在电话的 8 kHz 输入路径上保留原来的说话检测、让话判断、保持和打断逻辑。授权合成帧到达后即可尝试播放，最多在途 3 帧，共 60 毫秒。每次实际发出一帧才从原事件线程续送。使用 24 kHz 同步确认的适配器仍由输入逐帧驱动。接入端在 RTP 可读、上行到达或补静音到期时唤醒同一线程。丢包、播放端抖动和已经进入浏览器缓冲的声音均不受这 60 毫秒约束。

同机独立业务可以在拨测站运行 `bash start.command direct --dual --atd --local-downlink`。仅适用于本机 9989 的 20 毫秒 PCMU 内线，要求启动器管理三台同机 JVM，不能搭配 --full。业务 JVM 在原 RTP 发出后向私有 Unix 域流套接字非阻塞复制该包。路径取自权限为 0700 的 目录、通话标识和端口。接入端按 RTP 序号取先到的有效包，跨 65535 回绕时仍只播放一次。9989 的同批接管时钟从 8 字节扩展到 12 字节，新增的 4 字节只记接收进度。接管原对话时继承该值，防止迟到的第二份包在另一个进程被当作新包。新建对话清零。各接入实例须由同一批启动器加载同一包。路径不存在、连接失效或短写时继续使用原 UDP，备用接管时尝试建立新连接。已丢帧不会在本通里重传。关闭时释放端点，重启不带该参数即可只走 UDP。此选项增加同机包复制与文件描述符用量。浏览器仍走 WebRTC。

定位间歇可另加 `--frame-timing`，默认关闭。仅当 HTTP、SIP 和 RTP 都显式绑定 127.0.0.1 才会记录 MEDIA_FRAME。数值为 PID、单调纳秒、步骤、端口或组件、两个关联值和累计溢出数。OPEN 连接组件与端口，MODEL 和 QUEUE 标识各队列的顺序与深度，PICK 标识取帧，SEND 标识发送包号和 RTP 时间戳，RECEIPT 关联实际发包，READ 与 LOCAL 标识去重后的接收路径。该诊断不记录音频和识别文字，单独的 4096 项日志队列满时丢弃计时记录。大量日志会干扰压测，仅在隔离复现时使用。

## 直连媒体与业务恢复的边界

`9989` 的上行保护、下行双发与业务恢复使用不同开关。只启用与当前拓扑匹配的能力。回退时撤去对应的启动参数，保持 FreeSWITCH 与普通 SIP 入口独立。

### 音频从哪里断

1. 当语音和尾部静音同时涌入，10 帧抖动缓冲可能先挤掉最早的短音。`--guard-uplink` 只在回环绑定且业务号码是 9989 时启用。G.711 的队首有声音、时间跨度受限且存在连续数字静音时，优先删除其中一帧较早的静音，保留最新帧。其余情况沿用原淘汰规则，不扩大队列。外部打断、保持和桥接须丢弃旧的上行积压。补丁和构建顺序在 `patches/media-core-rtp-g711-overflow.patch` 与 `scripts/bootstrap-media-core.sh`，不要直接改相邻源码。
2. 如果上行已经送达，按 `FORWARD → INPUT → ATD_INPUT → LISTEN → FINAL → RESULT → COMMIT → SYNTH → AUDIO` 核对是否进入判轮、提交、合成与播放。`DRAFT`、`WITHDRAW` 仅为准备和撤回，不能当作正式回答。`EMPTY`、`SILENT`、`SYNTH_FAILED` 和 `REPLY_TIMEOUT` 各自计数。数字静音不应启动话轮。工作台和 SIP 使用相同的授权检查，另见[级联话轮规则](atd-cascade.md)。
3. 已提交的电话回答每次按真实发包回执补一帧。巡检定时器只投递检查任务，话轮事件线程等实际事件，避免在上行停顿时和定时任务共用等待期限。`REFILL` 行的倒数第二列为从发包回调到处理该回调的纳秒数，最后一列为诊断队列累计丢失事件数。不要扩大三帧上限来掩盖调度迟到。
4. `--hot-audio` 依赖 `--dual --rearm --protect-seat --atd --local-downlink`。业务端对原包建立两份私有下行。备用只在已获得对应租约时收听，异常断开按 200 ms 最小间隔重连，接手时继承同一连接、半包与已消费序号。`SHADOW` 是有意的备用副本，同一接入重复接收才属于重复读取。每帧只需一端能发到浏览器，不能把两份副本的总数当作有效帧数。

### 多坐席与单业务故障

- `--seats 7001,7002` 启用共用队列。`gateway.direct.assistance-pool` 须包含 `assistance-seat` 并属于 `web-seats` 的子集。`web-seats` 与 `agents` 不能复用同一号码。每个号码有单独口令和一个接听位置。拒接只撤销本人的候选资格。一次领取同时校验队列、通话和座席占用，跨接入进程按号码和角色持有文件锁。备用接听还须出示同次预约的一次性凭证。接入进程应共用该批私有目录，不能用远程文件系统模拟两台主机。
- `--recover-business` 仅允许 `--dual --rearm --protect-seat --atd` 的本机受管业务。启动器复查进程、端口与健康状态后原子发布业务代次，最多补位三次。原内线不再向下一代发包、不重拨、不重放业务。持有本通转接资格的手动来电可在 30 秒内转人工，排队和接听沿用原转接时限，退出人工后可在 30 秒内再次转接。若没有操作则释放通话。它不恢复已丢失的 AI 上下文，不在主叫未申请时自动开通人工监听。
- 两个接入共享原业务时，只计算一份 AI 资源。故障导致的录音中断必须保留不完整标志。对外的 40 个媒体位置、可接人工坐席数与真实模型并发容量分别计量。
- 单独托管的接入至业务网络可用[独立业务节点](direct-relay.md)。该模式与上述本机业务恢复互斥，使用双向 TLS。未指定参数时不建立远程连接。

业务错误和启动器发现进程死亡可能先后到达。只有仍持有转人工资格的受管通话，才会在原内线媒体异常或已配对备用先失去交接目录时最多等 600 ms 确认代次已退役。两条接入分别核对。建呼失败、无效配对、用户和远端明确挂断均不进入此窗口。未看到代次变化时按原有媒体故障结束。主动挂断不走此分支。业务重建只用于新来电。双入口无法消除单一业务节点的故障。

### 9927 本机复述的可选构建

`scripts/build-direct-echo.sh` 默认只叠加原收包时钟补丁。可选择额外的 `--with-readback`，从锁定的 Active Call 提交及本机 Cargo 缓存离线构建。请使用新的空路径，安装成独立名称，保留 `active-call` 和 `active-call-clock`。如外部 shell 定义了与编译器无关的 `AR`，需在该构建进程还原为有效的归档器或移除该环境变量。

~~~bash
work="$(mktemp -d)"
env -u AR bash scripts/build-direct-echo.sh --with-readback "$work/readback"
mkdir -p target/direct/peer
install -m 755 "$work/readback/target/debug/active-call" target/direct/peer/active-call-readback
~~~

拨测端显式选择 `--local-voice --input-clock --stable-readback`。只有使用该可执行文件、启用本机直连、设置复述标志、目标分机为 9927 且合成端点为本机 19416 时，才附带固定采样种子 42。固定采样种子只控制采样随机性，不保证发音准确。
