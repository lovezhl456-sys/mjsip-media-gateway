# 语音测试 · 在浏览器拨打 9989 或 9988

[业务剧本](../playbooks.md)启用时，测试面板可拨 9988，也可以从剧本页点「试拨 9988」预填。通话中显示按键盘。同时支持数字、星号与井号。该分机的固定话术不调用文字模型，与 9989 共享接听许可。服务端只在对话已激活、号码匹配且路由明确启用剧本时接收按键。浏览器沿用 `voice-test.v1` 控制消息，发送 `{"type":"keypad","seq":1,"digit":"1"}`，同连接按递增序号处理，每个编号只生效一次。音频 RTP 格式不变。

[站点发布](diagnostics.md) · [配置表](configuration.md) · [原有电话入口](../architecture/README.md) · [语音中控](http://127.0.0.1:8080/voice-center/)

在可信本机的语音中控顶部打开 **语音测试**，输入 `9989`，确认席位可接听并同意使用当前文字工作流后点 **拨打**。浏览器会请求麦克风权限。受管日常通话使用 GPT，必要的转写文字和上下文会发给模型。原始语音留在本机，沿用日常不录音策略。建议使用耳机。静音时上行仍以正常速度传编码静音。

- **通话中**可以收起面板，切换到历史、架构或其他页面看资料。顶部显示通话时长和挂断按钮。刷新或离开网站会结束通话。声音中断时先检查两向包数、麦克风权限和播放队列。
- **结束后**，启用日常诊断的通话可点“查看通话诊断”。服务端关闭时仍可看已发布的合成归档。停机时从电话管理页按需启动，等 9989 合成自检通过后再拨，打开面板不会启动服务。
- **只测内部分机**。网页与原生 SIP 来电共用一席、现有路由和额度。网页不向任意 SIP URI 转发，也不需要 FreeSWITCH、RustPBX、WebRTC 或浏览器插件。旧 SIP.js 浏览器客户端、原生 UDP 与已有 Agent 媒体协议均保留。

## 只检查音频链路

在 [通话控制的音频质量页](http://127.0.0.1:8080/voice-center/#control?tab=quality) 可做 WebRTC 双频回环。需要启用网页试拨、呼控目录、回环媒体监听和 [Nginx 同源代理](../../deploy/voice-center.conf.in)的 `api/operations/rtc`。测试使用 Web Audio 生成音，不请求麦克风、不拨号码、不调用模型。相同浏览器再次测试应能取得新通道。控制台显示实际选中的 ICE 路径、接收包、掩蔽样本和网关发包回执，见[自检原理与资源释放](../architecture/transport.md#webrtc-自检)。

返听媒体关闭异常时，`speech.gateway.probe.quarantined` 为 1，`speech.gateway.probe.cleanup.failed` 累加。该进程保留这个端口名额并拒绝再次返听。普通通话仍能使用其他空闲名额。停止接入并等在途通话结束后，排查清理原因再重启进程，核对隔离标记与空闲名额。停机即使遇到返听异常也会取消排队建呼、回收其他通话，再报告原始失败。

这项自检独立于下面的单连接电话。鉴别网页试拨单向无声时，还应实际核对 WebSocket 的收发和播放回执。

## 播放缓冲与呼控

网页默认积累 3 包起播。使用[本机策略](../operations.md)改变包数后，Java 在本通媒体开始前发送 `{"type":"buffer","frames":4}` 一类消息。工作线程只接受 2–5 的整数并交给音频线程。已打开的旧版网页在切换非默认档位前须刷新。发送、渲染、欠载、补帧和过期丢弃分开查看。通话中收起弹窗即可操作当前腿。

## 数据通路

```mermaid
flowchart TB
  UI["面板与麦克风"] -->|"用户拨号"| Worker["网络 Worker"]
  UI -->|"采集"| Audio["AudioWorklet · 连续重采样"]
  Audio -->|"每 20 ms 到达 160 个采样"| Worker
  Worker -->|"解码、按代次清除"| Audio
  Audio -->|"播放进度"| Worker
  Worker <-->|"同一个 WS · voice-test.v1"| In["8080 · /voice-center/voice-test/ws"]
  In <-->|"升级后双向传输"| Adapter["19792 · VoiceTestSocket"]
  Adapter <-->|"SIP 文本"| Dialog["VoiceDialog / TelephoneSeat"]
  Adapter <-->|"完整 RTP 和回执"| Media["WsRtpMediaSession / VoiceWriter"]
  Dialog -->|"准入、应答、挂断"| Session["SessionManager / GatewaySession"]
  Media <-->|"PCM 和发送回执"| Session
  Session <-->|"复用现有判轮、识别、回答和取消"| ATD["ATD 级联"]
```

[协议组件](../../components/voice-test-ws/src/main/java/com/remond/voicetest/VoiceDialog.java)处理 SIP 对话、媒体协商、RTP 时钟与串行写入。它不依赖 Spring、模型或数据库。网关[接入层](../../src/main/java/com/remond/speechgateway/voicetest/VoiceTestSocket.java)管理来源、授权与生命周期。[媒体适配器](../../src/main/java/com/remond/speechgateway/media/WsRtpMediaSession.java)直接交付 8 kHz 单声道 PCM16LE，不向 UDP 发送占位 SDP，也不从原端口池分配媒体端口。[网页组件](../../console/dial/panel.js)仅在打开语音测试时加载。

## 启用、回退与验收

1. 用 [Java 构建说明](reproduce.md)生成网关和两个独立组件，部署包含 `voice-test-ws` 的同版 JAR、`deploy/java-atd.sh`、[Nginx 模板](../../deploy/voice-center.conf.in)及站点资源。受管日常部署必须走配套发布流程，保留上一版本与评测指针。
2. 受管日常 `mjsip_daily_gpt` 使用启动脚本时默认启用。脚本接受 `MJSIP_ATD_VOICE_TEST=true` 或 `false`。其他配置和直接启动 JAR 默认关闭。只向允许的内部 ATD 分机开放，按键盘还要求启用 9988 剧本。独立评测、自检专用通道不能由网页冒用。裸 JAR 通过 `--gateway.voice-test.enabled=true` 显式启用。需要联机席位状态、同源站点及回环反向代理，单加开关不会创建网页。
3. [发布站点](diagnostics.md)时保留 `archive` 并核对 `dial` 目录。只转发精确 WS 路径至 `127.0.0.1:19792/v1/voice-test/ws`。保留 Origin、Host、回环来源和专用子协议约束，不传 Cookie、凭据、转发头或压缩扩展。站点端口更换时，须同步修改 `gateway.voice-test.console-port`、浏览器入口及 CSP。默认只接受本机 `http://127.0.0.1:8080` 和 `http://localhost:8080`。可信同源是使用前提，不用于多人或公网环境。
4. 首次加载通过 [8080 导航](http://127.0.0.1:8080/) 进入。未开放号码、拒绝麦克风、停机、忙线和断线均应有明确反馈。开发者工具应只见一个拨测 WS，其内有 INVITE、ACK、双向带头 RTP、BYE 和应答。要关闭时排空，受管环境按版本回退，手工部署设置 `MJSIP_ATD_VOICE_TEST=false` 并重启。移除精确代理时保留原诊断路由。
5. 本地静态测试不拨号。以下第三条命令需要本机已准备 Playwright 和浏览器，明确允许占用空闲测试席位后才执行。通过 `PLAYWRIGHT_MODULE`、`PLAYWRIGHT_EXECUTABLE_PATH` 可指定本机已安装的路径。它使用虚拟静音麦克风，验证包格式、切页、挂断、刷新与重拨，真实听感须另用已授权的语音材料复核。

```bash
./scripts/mvnw -pl components/voice-test-ws verify
node --test console/tests/*.test.mjs console/tools/*.test.mjs
node console/tests/voice-browser.mjs --allow-synthetic-call
# 仅在 9988 使用随包 service 第 1 版模拟业务且已允许临时占用席位时执行
node console/tests/voice-browser.mjs --allow-synthetic-call --playbook-demo
```

## 线路约定

| 类别 | 约定 |
|---|---|
| WS | 一通一连接，子协议 `voice-test.v1`。应用以完整 WS 消息分流，[RFC 7118](https://www.rfc-editor.org/rfc/rfc7118.html#section-4.1) 的 `sip` 子协议不能混发 RTP |
| SIP | 每条文本一条完整请求或响应，固定域 `voice.invalid`，单个 INVITE、无分叉，用 Call-ID、两端 tag、CSeq 和 Via branch 关联。支持 OPTIONS、ACK、CANCEL、BYE。CANCEL 遇到成功应答时仍完成 ACK 与 BYE |
| 协商 | `application/sdp` 使用私有 `m=audio 9 X-VOICE-WS/RTP/AVP 0 8`，`a=sendrecv`、`a=ptime:20`。9 是占位，输入不接受外部媒体地址。服务端选 PCMU 或 PCMA，网页默认先选 PCMU。v1 不协商 RTCP、扩展、DTMF、注册或转接 |
| 媒体 | 一条二进制消息一个 [RTP v2](https://www.rfc-editor.org/rfc/rfc3550.html#section-5.1) 包，12 字节固定头加 160 字节 G.711。双向独立 SSRC，每方向每秒 50 包，连续包序号加 1、采样时钟加 160。跳过陈旧上行时保留时间缺口，不补发积压。下行以独立 20 ms 时钟排期，前一个媒体包写完至少 10 ms 后才允许发下一包。迟到不足 40 ms 时逐步回到原节拍，更长的停顿跳过过期时钟槽。控制消息不等待媒体时钟 |
| 播放 | 单一写入器推进代次并清理旧帧，`clear` 先于新一代媒体。播放端清除缓冲及重采样状态后发 `cleared`，已渲染进度用 `rendered` 报告。Java 发送回执、浏览器渲染和物理设备出声是三个时刻 |
| 结束 | 收到 BYE、连接断开、未等到 ACK、媒体超时或写入异常会停止音频并取消会话。等媒体回调与业务释放后归还席位。不会自动重拨或改走其他号码 |

## 如何读时间

接通耗时从发起 WS 握手到收到 INVITE 成功应答。下行首包从接通开始计算，可能是静音。停声到返听根据同一浏览器音频时钟上的麦克风末声和下一段有效返听估算，计入可用的设备输出延迟估值，可能包含承接语。环境噪声、回声和叠说都可能影响读数。正式正文延迟在单通诊断中另看 `last_voice` 与 `first_content`。端到端验收以独立采集的合成双轨和听辨为准。

TCP 有序传输使后发控制不能越过已排队的声音。发送端控制在途帧数，浏览器集齐三帧开始播放，正常间隔下第一帧等待约 40 ms。若播放时队列降至最后一帧，且超过 160 ms 没有下行人声，只有 G.711 静音级别的帧才可以等待额外 20 ms 补充缓冲。同一帧最多等待一次，等待期间不计已播，不为语音帧增加固定等待。清队列时同步清除等待。悬停播放统计可看补缓冲次数。队列达到五帧仍有新包到达时丢弃陈旧积压。打断直接清队列，无需等这段声音播完。观察上行丢弃、播放欠载、过期帧、代次清理及两个方向的包数。测试覆盖本机这一段，不能代表公网 UDP 质量或其他终端的扬声器延迟。

macOS 上通过 launchd 按需启动电话时，核对作业的 `ProcessType=Interactive`，避免默认后台定时器合并破坏 20 ms 媒体节拍。用有声样例从网页实际拨打，双向包速应接近每秒 50 包。若持续偏低，先查 `ws_media` 的上行过期数 `discarded` 和下行时钟错过数 `overruns`。原 SIP/UDP 自检单独通过不能证明网页通话连续。
