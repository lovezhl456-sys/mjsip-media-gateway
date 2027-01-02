# 通话控制与多腿信令

从[语音中控](http://127.0.0.1:8080/voice-center/#control)选择来电，或从单通诊断的「通话信息」进入「转接与信令」。拨号后可以收起通话窗口，保持电话接通。日常 9989 和剧本 9988 仍共用一个席位。没有配置额外坐席时，转人工按钮停用。手动桥接只在同一实例已接通两条可控线路时可用。

## 权限与生命周期

- 裸 JAR 默认关闭。配置 `gateway.operations.directory` 为独立私有绝对目录。受管脚本在 `MJSIP_PLAYBOOK_DIR` 下使用 `operations/`。目录独立于网站、录音和只读程序包。一个运行实例使用一个目录。启动时加载档位和已登记的提示，超界配置或不支持的本机音频会阻止启动。
- [代理清单](../deploy/voice-center.conf.in)只允许本机访问 `api/operations/` 下五个固定入口。`GET workspace` 返回可控腿、可用提示、策略、近期根编号和本进程操作票。`GET trace?id=根编号` 查询事件。`POST command`、`POST policy`、`POST rtc` 要求 JSON、同源 Origin、`X-Voice-Operation` 操作票。所有请求带 `X-Voice-Console: 1`。重启后重新读取工作区。请求体最多 8192 字节。
- [命令执行](../src/main/java/com/remond/speechgateway/operations/CallDesk.java)要求随机 UUID `commandId`、`action`、绝对毫秒 `expiresAt` 和 `target`。目标从 `lines` 取 `callId`、`leg`，加上控制快照的 `expectedRevision` 和 `generation`。操作期限在 30 秒以内，限制受理时间。最近 1024 条命令可用完全相同的参数重取结果。变更同编号的参数、失效代次、已挂机和自桥接均拒绝。跨腿变更与坐席分配串行。开机自检、探针和主备保护腿不接受人工控制。
- `workspace` 的 `lines` 按通话实例分开采样。`audioAt` 和 `acousticAt` 是两类指标上次成功的 Unix 毫秒时间，0 表示尚无成功样本。`audioStatus` 和 `acousticStatus` 的 `ok` 表示成功，`pending` 表示等待，`busy` 表示队列已满，`failed` 表示这次采样失败。后三种保留上一次有效值，首次缺失时对应对象为空且缺失的收包数为 -1。每类最多 8 个并行任务、排队 32 个，同一通同类只采一次。整次请求用于等待采样的预算为 40 毫秒。控制代次独立读取，判断能否操作请使用 `controls`。
- 输入或输出静音时，媒体 Agent 连接以 1008 和 `media direction muted` 关闭。先解除两个方向的静音，再建立新连接。已绑定时须先断开再改变静音。断开会清空半帧，静音期的数据不补发。
- `queued` 表示已受理。按回复中的 `ref` 在轨迹中查提示、转接尝试或桥接的后续事件。挂机等待原通话栈发送 BYE 和释放资源。回切失败会释放异常线路。启用直连扩展前先核对[本机直连约束](direct-local.md)，操作台不能输入 SIP 地址或任意拨号。

工作区写入的 JSON 未知字段、重复键、类型不匹配和格式错误返回 400。已解码的命令缺必要参数、指令不存在、方向错误、提示未登记或试图自桥接返回 422。过期命令、代次或版本冲突、接入顺序冲突返回 409。参数无效的命令若有 `state=invalid`，改正后请换用新编号。

### 判断控制失败后能否继续

控制回调抛错时，命令返回 500 与 `state=failed`。请用原 `commandId` 查看轨迹，或以完全相同的正文重取结果。`before` 和 `generation` 记录变更前后的代次。`step` 指出进入控制、切换代次、通知保持或恢复等步骤。`recovery` 为 `unchanged` 时媒体去向未变，`restored` 表示已恢复，`ending` 表示无法恢复并已请求结束，`superseded` 表示后续操作已接管。请重新读取工作区再决定下一条命令。撤销的代次和提示队列不会复用。恢复不代表已经向电话发声，有新语音时还要检查相应新代次的 `speech_tx`。

| 操作 | 附加参数 | 可观察结果 |
|---|---|---|
| `play` | `clip`、`direction=output`、`mode=ifIdle/replace/enqueue` | 当前腿切出语音流程，提示进入队列。单腿可再等候三条。替换会撤销旧提示与队列。每条有独立首帧和尾帧回执 |
| `pausePlayback`、`resumePlayback`、`stop` | 当前 `playId` | 按已发出的 20 ms 帧保存位置。UDP 独占提示最多预送六帧，受实际队列容量限制，撤销时丢弃尚未发出的部分。停止清空队列。暂停不可用于实时合成流。发送停滞两秒终止当前播放并恢复原线路 |
| `setMute` | `direction=input/output` 与布尔 `muted` | 输入静音阻止本腿声音流向语音处理或对端。输出静音阻止本腿收到新音频。解除不补发旧内容。按键独立进入当前允许的流程，桥接时不送往 AI。录音策略保持原线路设置 |
| `hold`、`resumeCall` | 当前腿 | 本地静默保持，暂停剧本计时并撤销确认。恢复重问当前输入。没有发起 SIP 重协商 |
| `requestTransfer`、`cancelTransfer` | 取消须有同一主叫的 `attemptId` | 只能请求已登记的 `gateway.direct.playbook-seat`。排队、振铃、协议响应、媒体绑定和恢复分开记录。取消后迟来的接听仍回 ACK 并释放 |
| `bridge`、`unbridge` | 双方各自的目标快照 `target` 和 `peer`、`scope=resumeBoth`，解桥带 `bridgeId` | 两边都成功才建立桥接。单边失败时只撤销本次操作取得的保持和绑定，任一端离开后另一端恢复。失败轨迹 `bridge / rollback` 标明保持、互绑或登记阶段。已接通的坐席用主叫的 `scope=releaseSeat` 和 `bridgeId` 结束人工并回切 |
| `hangup` | `scope=leg/all` | 结束当前腿或双方。主叫单腿离开也会撤销依赖它的坐席作业。结束独立坐席腿后主叫可回切 |

`test` 是四段分频测试音。可在私有目录的 `prompts/` 下登记 `wait.wav` 和 `repeat.wav`。只加载 8 kHz、16 位有符号小端、单声道 WAV，每条 20 ms 到 30 秒。部署前核对话术和声音。浏览器只能选择登记编号，不接收音频路径、URL 或任意文本。

## 信令与证据

[追踪器](../src/main/java/com/remond/speechgateway/operations/TraceHub.java)在 UDP、网页拨号、浏览器直连和本地外呼的实际收发点记录。A 是来电，B1、B2 依次表示尝试。没有媒体会话时仍可查询失败响应。浏览器坐席和两条独立电话通过桥接编号、对端根编号关联。同机对端接手另记版本和尝试，各进程独立计时。

按采集序号和相对时间读事务，核对方向、CSeq 方法、响应码、分支与两个标签的本通匿名编号。`200 CANCEL` 只确认取消请求。`200 INVITE` 也要结合 ACK、桥接、双向首帧和释放判断结果。`speech_tx` 是本端检测到的首段非静音发送，`rendered` 由网页音频线程报告。二者均不能证明远端用户理解了内容。

原始 SIP、号码、鉴权字段、按键内容、转写和声音不进该轨迹。线路策略中的号码是已配置的路由。单实例至多保留 192 个热记录，每通 64 条腿和 256 条事件。连续同类重传折叠。收尾后后台原子更新 `signals.json`，保留最近 80 通。没有媒体的请求等待最多约 35 秒空闲，已建立会话释放后留约 3 秒收尾。溢出和落盘错误在页面提示。进程意外退出可能丢失未落盘的近期事件。

## 每条腿的缓冲

在「媒体缓冲」选择该线路的传输方式。[配置表](deployment/configuration.md)列出取值。`POST policy` 使用当前 `revision` 和 `choice`，后者含 `route`、`transport`、`profile`，自定义时另传整数 `value`。写入 `buffers.json` 成功才切换内存快照。时钟、编码和声学处理可独立继承。档位和各项均选择「继承」才移除整条覆盖。每条腿建立时按本机覆盖、路由设置、全局默认的次序取值。网页拨测使用独立的播放包数。

验证时分别对照立即送音和延迟送音，使用相同音源与负载检查首尾、顺序、漏音、打断、恢复和释放。按实际两端的迟到与丢包分布选择档位。预设只选择起点。启用自适应后，播放目标可在同一通内变化。既有 `choice` 可追加 `settings`，包含 `pacing`、`codecs`、`frontend`。没有设置时按本机默认值解析。`workspace.media` 描述引擎是否可用，`policies[].effective` 描述下一通设置，`lines[].audio` 与 `lines[].acoustic` 为正在通话的本腿数据。

### 阅读音频质量

在「通话控制 → 音频质量」按通话腿核对负载号、RTP 时钟和解码采样率。默认跟随在通电话或最近接通的记录。手动选择后固定该通，未接通的来电保留信令和缺少音频的说明。上行 `arrived` 计原包，`decoded` 计 20 ms 帧。包长非 20 ms 时先核对 `packets10Ms` 到 `packets40Ms`，避免直接相减。相同包长下，收包与解码差额可能包含等待出队、迟到、重复、换源与容量舍弃。缺口等待时有后续包称为有后包的缺口，暂时无后包记为欠载。停发后也可能触发补偿，不据此推算链路丢包。`plcMs` 与 `fecDecodedMs` 是按时隙累计的波形补偿和含冗余解码，`fecAttemptMs` 只说明当时可借下一包。

对端最近一次接收报告反映本机发出去的那条流。发送端先对报告做平滑，再选 0、1、5、10、20% 的预期丢包档位。超过 30 秒没有对应新报告时估计失效。人声检测分母是各自有效块数。观察模式不改变音量。结束后读取 `buffer / quality` 快照，原有固定 G.711 和早期记录允许缺少字段。网页拨测的上行序号和浏览器播放证据单独读取。

### 查找声音缺口

先比较连续包相对媒体时钟的最大额外等待、最大播放调度间隔和上行处理 P99。到包迟、线程晚醒和解码处理过久要分开定位。分位数取直方图上界并限制到实测峰值。处理耗时用微秒，调度间隔用毫秒。超 20 ms 统计不含排队时间。时钟估计尚未稳定或为零时显示短横线。

启用[均衡前端](architecture/java-control.md)后，回声延迟按 8 kHz 采样点换算，衰减是最近一次匹配的能量比。弱声保留、噪声排除和近端保护是逐帧证据，不能用于推算真实用户的打断成功率。录音字段只统计原生宽带副本，未被允许的会话不会因查看此页开始录音。

网页拨测与本机呼控同时可用时，在「音频质量」选择「开始自检」可验证浏览器往返。客户端通过 `POST rtc` 的 `configuration`、`open` 和 `finish` 申请连接配置、提交 SDP 并回收本次随机编号。只显示本次路径与统计，刷新后清空。见[自检边界](architecture/transport.md#webrtc-自检)。

## 回归

使用已安装的 Playwright 和无头 Chromium，运行 `node console/tests/control-browser.mjs`。可用 `PLAYWRIGHT_MODULE` 和 `PLAYWRIGHT_EXECUTABLE_PATH` 指定本机安装。浏览器内存夹具刻意让后台刷新遇到慢请求，验证质量页选择不会丢失。无需运行电话。


从工程根目录在本地隔离 MySQL、合成语音与模拟业务环境运行。见[剧本回归](playbooks.md#回归入口)的准备条件。

```bash
PYTHONPATH=tests/media python3.12 -B -m atd.playbook --cases controls directory cancel_race transfer
node --test console/tests/control.test.mjs
```

## 错误与回退证据

外部控制命令继续使用原有 JSON。`CallDesk.Command` 在产生副作用前校验并解为 `ControlAction`。同一进程内缓存最近 1024 个命令回执。同编号同内容重复读取原结果，同编号不同内容返回 409。已知状态冲突仍是 `rejected`。意外执行异常按 `failed` 保存并返回 500。此时请核对通话状态，避免更换编号直接重试。格式错误为 400，字段不合法可返回 422，访问条件不符为 403，并发满时为 429。

在“通话控制”中选择通话和腿。`rollback` 同时记录双方、失败步骤、失败腿、原因、恢复情况和桥接编号。区分 `first_tx` 首帧发送、`resumed` 原通话恢复以及 `returned_to_ai` 转人工后回切。`media_released` 只表示已经归还媒体名额，`released` 表示会话标识也已释放。`media_quarantined` 表示关闭失败并隔离，不能据此重新使用该端口。

旁路的 `speech.gateway.observer.dropped` 区分积压、取消与关停，`speech.gateway.observer.failures` 区分音频、打断、关闭和超时。`speech.gateway.diagnostics.missed` 按诊断步骤累计，标签不使用原通话标识或供应商错误原文。旁路帧计数不能作为 RTP 丢包数。
